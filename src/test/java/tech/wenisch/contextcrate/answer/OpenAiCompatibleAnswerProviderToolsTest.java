package tech.wenisch.contextcrate.answer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.wenisch.contextcrate.answer.AnswerGenerationProvider.Message;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;

/** The wire format of a tool request to the crate's answer model, and of the model's reply. */
class OpenAiCompatibleAnswerProviderToolsTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final List<Object> TOOLS =
      List.of(Map.of("type", "function", "function", Map.of("name", "read_file", "parameters", Map.of("type", "object"))));

  private HttpServer server;
  private final List<String> bodies = new ArrayList<>();
  private volatile int status = 200;
  private volatile String reply;
  /** When set, the model keeps writing until the client hangs up, and {@link #hungUp} counts down when it notices. */
  private volatile boolean endless;
  private final CountDownLatch hungUp = new CountDownLatch(1);
  private OpenAiCompatibleAnswerProvider provider;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/chat/completions", exchange -> {
      bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      if (endless) {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (var out = exchange.getResponseBody()) {
          while (true) {
            out.write("data: {\"choices\":[{\"delta\":{\"content\":\"word \"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            Thread.sleep(5);
          }
        } catch (Exception clientGone) {
          hungUp.countDown();
          return;
        }
      }
      byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(status, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    server.start();
    var settings = mock(RuntimeProviderSettings.class);
    when(settings.effectiveAnswer()).thenReturn(new RuntimeProviderSettings.Answering(true,
        "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "agent-model", null, null, 30, 0.2, 700));
    provider = new OpenAiCompatibleAnswerProvider(settings, MAPPER);
  }

  @AfterEach
  void stop() { server.stop(0); }

  private static Map<String, Object> assistantToolCall() {
    var call = Map.of("id", "call_1", "type", "function", "function", Map.of("name", "read_file", "arguments", "{\"path\":\"a.txt\"}"));
    var message = new LinkedHashMap<String, Object>();
    message.put("role", "assistant");
    message.put("content", null);
    message.put("tool_calls", List.of(call));
    return message;
  }

  @Test
  void theRequestCarriesTheToolsTheConversationAndTheOptionsNonStreamed() throws Exception {
    reply = "{\"choices\":[{\"message\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}";
    var conversation = List.of(
        Map.<String, Object>of("role", "user", "content", "Read a.txt"),
        assistantToolCall(),
        Map.<String, Object>of("role", "tool", "tool_call_id", "call_1", "content", "hello"));

    provider.completeWithTools(List.of(new Message("system", "rules"), new Message("user", "sources")), conversation, TOOLS, "auto", false);

    JsonNode request = MAPPER.readTree(bodies.getFirst());
    assertThat(request.path("model").asText()).isEqualTo("agent-model");
    assertThat(request.path("stream").asBoolean(true)).isFalse();
    assertThat(request.path("max_tokens").asInt()).isEqualTo(700);
    assertThat(request.path("tools").get(0).path("function").path("name").asText()).isEqualTo("read_file");
    assertThat(request.path("tool_choice").asText()).isEqualTo("auto");
    assertThat(request.path("parallel_tool_calls").asBoolean(true)).isFalse();
    JsonNode messages = request.path("messages");
    assertThat(messages).hasSize(5);
    assertThat(messages.path(0).path("role").asText()).isEqualTo("system");
    assertThat(messages.path(1).path("content").asText()).isEqualTo("sources");
    assertThat(messages.path(2).path("content").asText()).isEqualTo("Read a.txt");
    // The assistant turn keeps its tool call (and its null content), and the result keeps the id that pairs them.
    assertThat(messages.path(3).path("tool_calls").get(0).path("id").asText()).isEqualTo("call_1");
    assertThat(messages.path(3).has("content")).isTrue();
    assertThat(messages.path(3).path("content").isNull()).isTrue();
    assertThat(messages.path(4).path("tool_call_id").asText()).isEqualTo("call_1");
  }

  @Test
  void optionsTheClientDidNotSetAreNotSent() throws Exception {
    reply = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}";

    provider.completeWithTools(List.of(new Message("user", "sources")), List.of(Map.of("role", "user", "content", "q")), TOOLS, null, null);

    JsonNode request = MAPPER.readTree(bodies.getFirst());
    assertThat(request.has("tool_choice")).isFalse();
    assertThat(request.has("parallel_tool_calls")).isFalse();
    assertThat(request.has("tools")).isTrue();
  }

  @Test
  void aReplyThatCallsToolsIsReturnedAsReceivedWithNoText() throws Exception {
    reply = """
        {"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[
          {"id":"call_9","type":"function","function":{"name":"read_file","arguments":"{\\"path\\":\\"a.txt\\"}"}}]},
          "finish_reason":"tool_calls"}]}""";

    var completion = provider.completeWithTools(List.of(new Message("user", "s")), List.of(Map.of("role", "user", "content", "q")), TOOLS, null, null);

    assertThat(completion.content()).isNull();
    assertThat(completion.finishReason()).isEqualTo("tool_calls");
    assertThat(completion.toolCalls()).hasSize(1);
    var call = (Map<?, ?>) completion.toolCalls().get(0);
    assertThat(call.get("id")).isEqualTo("call_9");
    assertThat(((Map<?, ?>) call.get("function")).get("arguments")).isEqualTo("{\"path\":\"a.txt\"}");
  }

  @Test
  void aTextReplyHasNoToolCalls() throws Exception {
    reply = "{\"choices\":[{\"message\":{\"content\":\"Done.\"},\"finish_reason\":\"stop\"}]}";

    var completion = provider.completeWithTools(List.of(new Message("user", "s")), List.of(Map.of("role", "user", "content", "q")), TOOLS, null, null);

    assertThat(completion.content()).isEqualTo("Done.");
    assertThat(completion.toolCalls()).isEmpty();
    assertThat(completion.finishReason()).isEqualTo("stop");
  }

  @Test
  void aModelWithoutFunctionCallingIsReportedWithItsStatus() {
    status = 400;
    reply = "{\"error\":{\"message\":\"tools is not supported by this model\"}}";

    assertThatThrownBy(() -> provider.completeWithTools(List.of(new Message("user", "s")),
        List.of(Map.of("role", "user", "content", "q")), TOOLS, null, null))
        .isInstanceOf(AnswerGenerationProvider.ProviderHttpException.class)
        .satisfies(e -> assertThat(((AnswerGenerationProvider.ProviderHttpException) e).status()).isEqualTo(400))
        // The upstream's own text is for the operator's log, not for the message that goes back to the client.
        .hasMessage("Answer provider returned HTTP 400");
  }

  @Test
  void aProviderWithoutToolSupportSaysSo() {
    AnswerGenerationProvider plain = new AnswerGenerationProvider() {
      public boolean available() { return true; }
      public String model() { return "m"; }
      public String complete(List<Message> messages) { return ""; }
      public void stream(List<Message> messages, java.util.function.Consumer<String> delta) {}
    };

    assertThatThrownBy(() -> plain.completeWithTools(List.of(), List.of(), TOOLS, null, null))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  // --- streamed tool turns ---------------------------------------------------------------------------

  private static final List<Message> LEADING = List.of(new Message("system", "rules"), new Message("user", "sources"));
  private static final List<Map<String, Object>> ASK = List.of(Map.of("role", "user", "content", "q"));

  private static String sse(String... events) {
    var out = new StringBuilder();
    for (String event : events) out.append("data: ").append(event).append("\n\n");
    return out.append("data: [DONE]\n\n").toString();
  }

  @Test
  void aStreamedRequestAsksForStreamingAndCarriesTheTools() throws Exception {
    reply = sse("{\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");

    provider.streamWithTools(LEADING, ASK, TOOLS, "auto", true, t -> {}, f -> {});

    JsonNode request = MAPPER.readTree(bodies.getFirst());
    assertThat(request.path("stream").asBoolean(false)).isTrue();
    assertThat(request.path("tools").get(0).path("function").path("name").asText()).isEqualTo("read_file");
    assertThat(request.path("tool_choice").asText()).isEqualTo("auto");
    assertThat(request.path("parallel_tool_calls").asBoolean(false)).isTrue();
  }

  @Test
  void textIsHandedOnPieceByPieceAndAddedUp() throws Exception {
    reply = sse(
        "{\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":\"\"}}]}",
        "{\"choices\":[{\"delta\":{\"content\":\"The file \"}}]}",
        "{\"choices\":[{\"delta\":{\"content\":\"says hello.\"}}]}",
        "{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}");
    var text = new ArrayList<String>();
    var fragments = new ArrayList<List<Object>>();

    var completion = provider.streamWithTools(LEADING, ASK, TOOLS, null, null, text::add, fragments::add);

    assertThat(text).containsExactly("The file ", "says hello.");
    assertThat(fragments).isEmpty();
    assertThat(completion.content()).isEqualTo("The file says hello.");
    assertThat(completion.toolCalls()).isEmpty();
    assertThat(completion.finishReason()).isEqualTo("stop");
  }

  @Test
  void aCallWhoseNameAndArgumentsArriveInPiecesIsPassedOnAsSentAndAssembled() throws Exception {
    reply = sse(
        "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_9\",\"type\":\"function\",\"function\":{\"name\":\"read_\",\"arguments\":\"\"}}]}}]}",
        "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"pa\"}}]}}]}",
        "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"th\\\":\\\"a.txt\\\"}\"}}]}}]}",
        "{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}");
    var text = new ArrayList<String>();
    var fragments = new ArrayList<List<Object>>();

    var completion = provider.streamWithTools(LEADING, ASK, TOOLS, null, null, text::add, fragments::add);

    // The client assembles by index, so each fragment goes on exactly as the model sent it.
    assertThat(fragments).hasSize(3);
    var first = (Map<?, ?>) fragments.get(0).get(0);
    assertThat(first.get("index")).isEqualTo(0);
    assertThat(first.get("id")).isEqualTo("call_9");
    assertThat(((Map<?, ?>) fragments.get(1).get(0)).containsKey("id")).isFalse();
    // And ContextCrate's own picture of the turn is the assembled call.
    assertThat(text).isEmpty();
    assertThat(completion.content()).isNull();
    assertThat(completion.finishReason()).isEqualTo("tool_calls");
    var call = (Map<?, ?>) completion.toolCalls().getFirst();
    assertThat(call.get("id")).isEqualTo("call_9");
    assertThat(call.get("type")).isEqualTo("function");
    assertThat(((Map<?, ?>) call.get("function")).get("name")).isEqualTo("read_");
    assertThat(((Map<?, ?>) call.get("function")).get("arguments")).isEqualTo("{\"path\":\"a.txt\"}");
  }

  @Test
  void parallelCallsAreKeptApartByTheirIndexEvenWhenTheirFragmentsInterleave() throws Exception {
    reply = sse(
        "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"a\",\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"p\"}},"
            + "{\"index\":1,\"id\":\"b\",\"type\":\"function\",\"function\":{\"name\":\"list_dir\",\"arguments\":\"{\\\"q\"}}]}}]}",
        "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":1,\"function\":{\"arguments\":\"\\\":2}\"}}]}}]}",
        "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\":1}\"}}]}}]}",
        "{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}");

    var completion = provider.streamWithTools(LEADING, ASK, TOOLS, null, null, t -> {}, f -> {});

    assertThat(completion.toolCalls()).hasSize(2);
    var one = (Map<?, ?>) completion.toolCalls().get(0);
    var two = (Map<?, ?>) completion.toolCalls().get(1);
    assertThat(one.get("id")).isEqualTo("a");
    assertThat(((Map<?, ?>) one.get("function")).get("arguments")).isEqualTo("{\"p\":1}");
    assertThat(two.get("id")).isEqualTo("b");
    assertThat(((Map<?, ?>) two.get("function")).get("name")).isEqualTo("list_dir");
    assertThat(((Map<?, ?>) two.get("function")).get("arguments")).isEqualTo("{\"q\":2}");
  }

  @Test
  void aServerThatRepeatsTheNameInEveryFragmentDoesNotDoubleIt() throws Exception {
    reply = sse(
        "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"a\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\"}}]}}]}",
        "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"a\",\"function\":{\"name\":\"read_file\",\"arguments\":\"}\"}}]}}]}");

    var completion = provider.streamWithTools(LEADING, ASK, TOOLS, null, null, t -> {}, f -> {});

    var call = (Map<?, ?>) completion.toolCalls().getFirst();
    assertThat(((Map<?, ?>) call.get("function")).get("name")).isEqualTo("read_file");
    assertThat(((Map<?, ?>) call.get("function")).get("arguments")).isEqualTo("{}");
  }

  @Test
  void aStreamedRequestTheModelRejectsIsReportedWithItsStatusNotItsText() {
    status = 400;
    reply = "{\"error\":{\"message\":\"tools is not supported by this model\"}}";

    assertThatThrownBy(() -> provider.streamWithTools(LEADING, ASK, TOOLS, null, null, t -> {}, f -> {}))
        .isInstanceOf(AnswerGenerationProvider.ProviderHttpException.class)
        .satisfies(e -> assertThat(((AnswerGenerationProvider.ProviderHttpException) e).status()).isEqualTo(400))
        .hasMessage("Answer provider returned HTTP 400");
  }

  @Test
  void aListenerThatEndsTheAnswerIsNotReportedAsABrokenResponseAndTheModelIsHungUpOn() throws Exception {
    endless = true;
    var seen = new ArrayList<String>();

    assertThatThrownBy(() -> provider.streamWithTools(LEADING, ASK, TOOLS, null, null, piece -> {
      seen.add(piece);
      if (seen.size() == 3) throw new AnswerCancelledException();
    }, f -> {})).isInstanceOf(AnswerCancelledException.class);

    assertThat(seen).hasSize(3);
    assertThat(hungUp.await(10, TimeUnit.SECONDS)).as("the model was still being written to").isTrue();
  }

  @Test
  void aListenerThatEndsAPlainAnswerIsNotReportedAsABrokenResponseEither() throws Exception {
    endless = true;
    var seen = new ArrayList<String>();

    assertThatThrownBy(() -> provider.stream(LEADING, piece -> {
      seen.add(piece);
      if (seen.size() == 3) throw new AnswerCancelledException();
    })).isInstanceOf(AnswerCancelledException.class);

    assertThat(hungUp.await(10, TimeUnit.SECONDS)).as("the model was still being written to").isTrue();
  }
}
