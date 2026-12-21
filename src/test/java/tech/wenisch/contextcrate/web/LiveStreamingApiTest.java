package tech.wenisch.contextcrate.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tech.wenisch.contextcrate.domain.ApiKey;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.repository.ApiKeyRepository;
import tech.wenisch.contextcrate.repository.CrateRepository;
import tech.wenisch.contextcrate.storage.Hashing;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Answers reach the client while the model is still writing them. Each test holds the stub model back after its first piece until
 * the test itself has <em>received</em> that piece from ContextCrate over a real socket: if ContextCrate collected the answer first,
 * the piece could not arrive, the stub would wait in vain and give up, and the test would say so.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
    "contextcrate.index.backend=lucene",
    "spring.datasource.url=jdbc:h2:mem:live-streaming;DB_CLOSE_DELAY=-1"
})
class LiveStreamingApiTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(30);
  /** Marks the place in the stub's script where it waits for the test. */
  private static final String GATE = "<gate>";

  private static String content(String text) {
    return "{\"choices\":[{\"delta\":{\"content\":\"" + text + "\"}}]}";
  }

  private static final String TOOLS = """
      "tools":[{"type":"function","function":{"name":"read_file","description":"Read a file",
      "parameters":{"type":"object","properties":{"path":{"type":"string"}}}}}]""";

  @LocalServerPort int port;
  @Autowired CrateRepository crates;
  @Autowired ApiKeyRepository keys;
  @Autowired JdbcTemplate jdbc;

  private final JsonMapper mapper = JsonMapper.builder().build();
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
  private HttpServer upstream;
  /** What the stub model writes to a streamed request, in order. */
  private volatile List<String> script = List.of();
  /** After the script, the stub keeps writing until the client hangs up. */
  private volatile boolean endless;
  /** Opened by the test once it has seen what the stub wrote before {@link #GATE}. */
  private final CountDownLatch gate = new CountDownLatch(1);
  /** The stub gave up waiting for the test: the answer was not delivered while it was being written. */
  private final AtomicBoolean gaveUpWaiting = new AtomicBoolean();
  /** A write of the stub failed: nobody reads the model's answer any more. */
  private final CountDownLatch modelHungUpOn = new CountDownLatch(1);
  private String token;
  private UUID crateId;
  private long keepAliveWas;

  @BeforeEach
  void setUp() throws Exception {
    keepAliveWas = SseStream.keepAliveMillis;
    upstream = stubModel();
    crateId = crates.save(new Crate(UUID.randomUUID(), "Live crate", null, null)).getId();
    configure(crateId, false);
    token = "cc_" + UUID.randomUUID();
    keys.save(new ApiKey(UUID.randomUUID(), "live", token.substring(0, 12), Hashing.sha256(token),
        ApiKey.KeyType.CRATE, null, crateId, CrateMember.Role.VIEWER));
  }

  @AfterEach
  void tearDown() {
    SseStream.keepAliveMillis = keepAliveWas;
    gate.countDown();
    if (upstream != null) upstream.stop(0);
  }

  /** A streaming OpenAI-compatible model; anything that is not streamed (the verifier) is answered "yes". */
  private HttpServer stubModel() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newCachedThreadPool());
    server.createContext("/chat/completions", exchange -> {
      String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      if (!request.contains("\"stream\":true")) {
        byte[] body = "{\"choices\":[{\"message\":{\"content\":\"yes\"}}]}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (var out = exchange.getResponseBody()) { out.write(body); }
        return;
      }
      exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
      exchange.sendResponseHeaders(200, 0);
      try (var out = exchange.getResponseBody()) {
        for (String event : script) {
          if (event.equals(GATE)) {
            if (!gate.await(10, TimeUnit.SECONDS)) gaveUpWaiting.set(true);
            continue;
          }
          out.write(("data: " + event + "\n\n").getBytes(StandardCharsets.UTF_8));
          out.flush();
        }
        while (endless) {
          out.write(("data: " + content("word ") + "\n\n").getBytes(StandardCharsets.UTF_8));
          out.flush();
          Thread.sleep(5);
        }
        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
      } catch (IOException clientGone) {
        modelHungUpOn.countDown();
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
      }
    });
    server.start();
    return server;
  }

  private void configure(UUID crate, boolean verification) {
    jdbc.update("""
        insert into crate_rag_settings(crate_id, strict_grounding, allow_client_history,
          inline_citations, structured_sources, grading_enabled, answer_verification_enabled,
          retrieval_mode, retrieval_strategy, proposition_failure_policy, source_limit, allow_client_tools)
        values (?, false, true, true, true, false, ?, 'lexical', 'standard', 'fail-indexing', 8, true)
        """, crate, verification);
    jdbc.update("""
        insert into crate_provider_settings(crate_id, embeddings_enabled, embeddings_provider,
          answering_enabled, answering_base_url, answering_model)
        values (?, true, 'local', true, ?, ?)
        """, crate, "http://127.0.0.1:" + upstream.getAddress().getPort(), "live-model");
    jdbc.update("""
        insert into crate_index_generation(crate_id, generation, status,
          configuration_fingerprint, document_count, created_at, activated_at)
        values (?, 1, 'ACTIVE', 'initial', 0, current_timestamp, current_timestamp)
        """, crate);
  }

  private void verificationOn() {
    jdbc.update("update crate_rag_settings set answer_verification_enabled = true where crate_id = ?", crateId);
  }

  /** The lines of a response as they arrive. */
  private final class Lines implements AutoCloseable {
    private final java.util.stream.Stream<String> stream;
    private final Iterator<String> iterator;
    final List<String> read = new ArrayList<>();

    Lines(HttpResponse<java.util.stream.Stream<String>> response) {
      stream = response.body();
      iterator = stream.iterator();
    }

    /** Reads on until a line matches; null if the response ended first. */
    String until(Predicate<String> wanted) {
      while (iterator.hasNext()) {
        String line = iterator.next();
        read.add(line);
        if (wanted.test(line)) return line;
      }
      return null;
    }

    @Override public void close() { stream.close(); }
  }

  private Lines post(String path, String body) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/crates/" + crateId + path))
        .timeout(TIMEOUT)
        .header("Content-Type", "application/json")
        .header("Authorization", "Bearer " + token)
        .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    var response = http.send(request, HttpResponse.BodyHandlers.ofLines());
    assertThat(response.statusCode()).isEqualTo(200);
    return new Lines(response);
  }

  private Lines chat(String extra) throws Exception {
    return post("/v1/chat/completions", "{\"stream\":true," + extra + "\"messages\":[{\"role\":\"user\",\"content\":\"What is retention?\"}]}");
  }

  private Lines answers() throws Exception {
    return post("/answers", "{\"question\":\"What is retention?\"}");
  }

  /** A chat completion chunk that carries text. */
  private boolean isText(String line, String text) {
    if (!line.startsWith("data:") || line.contains("[DONE]")) return false;
    JsonNode delta = mapper.readTree(line.substring(5).trim()).path("choices").path(0).path("delta");
    return delta.path("content").isString() && delta.path("content").asString().equals(text);
  }

  private static boolean isNamed(String line, String event) {
    return line.replace(" ", "").equals("event:" + event);
  }

  // --- the OpenAI-compatible endpoint -------------------------------------------------------------

  @Test
  void aChatAnswerArrivesWhileTheModelIsStillWritingIt() throws Exception {
    script = List.of(content("Backups "), content("run "), GATE, content("nightly."), "{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}");

    try (var lines = chat("")) {
      assertThat(lines.until(l -> isText(l, "Backups "))).as("first piece, before the model finished").isNotNull();
      assertThat(lines.until(l -> isText(l, "run "))).isNotNull();
      gate.countDown();
      assertThat(lines.until(l -> isText(l, "nightly."))).isNotNull();
      assertThat(lines.until(l -> l.contains("[DONE]"))).isNotNull();
    }

    assertThat(gaveUpWaiting).as("ContextCrate held the answer back until the model was done").isFalse();
  }

  @Test
  void aChatAnswerThatNeedsVerifyingIsHeldBackAndTheConnectionKeptAlive() throws Exception {
    verificationOn();
    SseStream.keepAliveMillis = 100;
    script = List.of(content("Backups "), GATE, content("run nightly."));

    try (var lines = chat("")) {
      // While the model is silent the client gets comments, but no text.
      assertThat(lines.until(l -> l.startsWith(":"))).as("a keep-alive comment").contains("keep-alive");
      assertThat(lines.read).noneMatch(l -> l.contains("\"content\":\"Backups"));
      gate.countDown();
      assertThat(lines.until(l -> l.contains("[DONE]"))).isNotNull();
      // Then the verified answer comes in one piece.
      assertThat(lines.read).filteredOn(l -> l.contains("\"content\":\"Backups run nightly.")).hasSize(1);
    }
  }

  @Test
  void aToolTurnShowsItsTextAndThenItsCallWhileTheModelIsStillWriting() throws Exception {
    script = List.of(
        content("Let me look. "),
        GATE,
        "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{}\"}}]}}]}",
        "{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}");

    try (var lines = chat(TOOLS + ",")) {
      assertThat(lines.until(l -> isText(l, "Let me look. "))).as("text before the call").isNotNull();
      gate.countDown();
      var call = lines.until(l -> l.contains("\"tool_calls\":[{"));
      assertThat(call).isNotNull();
      assertThat(call).contains("read_file").contains("call_1");
      assertThat(lines.until(l -> l.contains("\"finish_reason\":\"tool_calls\""))).isNotNull();
      assertThat(lines.until(l -> l.contains("[DONE]"))).isNotNull();
    }

    assertThat(gaveUpWaiting).isFalse();
  }

  @Test
  void aClientThatLeavesMidAnswerEndsTheRequestToTheModel() throws Exception {
    script = List.of(content("Backups "));
    endless = true;

    try (var lines = chat("")) {
      assertThat(lines.until(l -> isText(l, "Backups "))).isNotNull();
      assertThat(lines.until(l -> isText(l, "word "))).isNotNull();
    } // closing the response drops the connection

    assertThat(modelHungUpOn.await(15, TimeUnit.SECONDS)).as("the model kept writing for nobody").isTrue();
  }

  // --- the native endpoint -------------------------------------------------------------------------

  @Test
  void aNativeAnswerArrivesAsDeltaEventsWhileTheModelIsStillWritingIt() throws Exception {
    script = List.of(content("Backups "), GATE, content("run nightly."));

    try (var lines = answers()) {
      assertThat(lines.until(l -> isNamed(l, "sources"))).isNotNull();
      assertThat(lines.until(l -> isNamed(l, "delta"))).isNotNull();
      assertThat(lines.until(l -> l.startsWith("data:"))).contains("Backups ");
      gate.countDown();
      assertThat(lines.until(l -> l.startsWith("data:") && l.contains("run nightly."))).isNotNull();
      assertThat(lines.until(l -> isNamed(l, "complete"))).isNotNull();
    }

    assertThat(gaveUpWaiting).isFalse();
  }

  @Test
  void aNativeAnswerThatNeedsVerifyingIsHeldBackAndTheConnectionKeptAlive() throws Exception {
    verificationOn();
    SseStream.keepAliveMillis = 100;
    script = List.of(content("Backups "), GATE, content("run nightly."));

    try (var lines = answers()) {
      assertThat(lines.until(l -> l.startsWith(":"))).contains("keep-alive");
      assertThat(lines.read).noneMatch(l -> isNamed(l, "delta"));
      gate.countDown();
      assertThat(lines.until(l -> isNamed(l, "verification"))).isNotNull();
      assertThat(lines.until(l -> l.startsWith("data:") && l.contains("Backups run nightly."))).isNotNull();
      assertThat(lines.until(l -> isNamed(l, "complete"))).isNotNull();
    }
  }

  @Test
  void aNativeClientThatLeavesEndsTheRequestToTheModel() throws Exception {
    script = List.of(content("Backups "));
    endless = true;

    try (var lines = answers()) {
      assertThat(lines.until(l -> l.startsWith("data:") && l.contains("Backups "))).isNotNull();
      assertThat(lines.until(l -> l.startsWith("data:") && l.contains("word "))).isNotNull();
    }

    assertThat(modelHungUpOn.await(15, TimeUnit.SECONDS)).as("the model kept writing for nobody").isTrue();
  }

  @Test
  void theStreamIsNotCollectedByAProxyInFront() throws Exception {
    script = List.of(content("Hi"));
    var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/crates/" + crateId + "/answers"))
        .timeout(TIMEOUT).header("Content-Type", "application/json").header("Authorization", "Bearer " + token)
        .POST(HttpRequest.BodyPublishers.ofString("{\"question\":\"q\"}")).build();

    var response = http.send(request, HttpResponse.BodyHandlers.ofString());

    assertThat(response.headers().firstValue("X-Accel-Buffering")).hasValue("no");
    assertThat(response.headers().firstValue("Cache-Control")).hasValueSatisfying(v -> assertThat(v).contains("no-cache"));
  }
}
