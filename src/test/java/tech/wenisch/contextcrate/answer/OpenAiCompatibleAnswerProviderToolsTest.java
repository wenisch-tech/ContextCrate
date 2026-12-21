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
  private OpenAiCompatibleAnswerProvider provider;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/chat/completions", exchange -> {
      bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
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
}
