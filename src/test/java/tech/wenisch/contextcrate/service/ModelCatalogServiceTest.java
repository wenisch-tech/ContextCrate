package tech.wenisch.contextcrate.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.wenisch.contextcrate.service.ModelCatalogService.Protocol;

class ModelCatalogServiceTest {
  private final ModelCatalogService catalog = new ModelCatalogService();
  private final AtomicReference<String> seen = new AtomicReference<>();
  private HttpServer server;
  private String base;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterEach
  void stop() { server.stop(0); }

  private void respond(String path, int status, String body) {
    server.createContext(path, exchange -> {
      seen.set(exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(status, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
  }

  @Test
  void readsTheOpenAiShapeSortedAndSendsTheKey() {
    respond("/v1/models", 200, "{\"data\":[{\"id\":\"b\"},{\"id\":\"a\"},{\"id\":\"b\"},{}]}");

    assertThat(catalog.list(Protocol.OPENAI, base + "/v1/", "secret")).containsExactly("a", "b");
    assertThat(seen.get()).isEqualTo("/v1/models Bearer secret");
  }

  @Test
  void readsTheCohereShapeAndSendsNoHeaderWithoutKey() {
    respond("/v1/models", 200, "{\"models\":[{\"name\":\"rerank-v3\"}]}");

    assertThat(catalog.list(Protocol.COHERE, base, "")).containsExactly("rerank-v3");
    assertThat(seen.get()).isEqualTo("/v1/models?endpoint=rerank null");
  }

  @Test
  void reportsFailuresWithoutRepeatingTheRemoteBody() {
    respond("/denied/models", 401, "internal detail");
    respond("/html/models", 200, "<html>internal detail</html>");
    respond("/other/models", 200, "{\"internal\":\"detail\"}");

    assertThatThrownBy(() -> catalog.list(Protocol.OPENAI, base + "/denied", "x"))
        .hasMessage("The endpoint rejected the API key (401)");
    for (String path : new String[] {"/html", "/other"})
      assertThatThrownBy(() -> catalog.list(Protocol.OPENAI, base + path, null))
          .hasMessage("The endpoint did not return a model list");
  }

  @Test
  void doesNotFollowRedirects() {
    server.createContext("/moved/models", exchange -> {
      exchange.getResponseHeaders().set("Location", "/target");
      exchange.sendResponseHeaders(307, -1);
      exchange.close();
    });
    respond("/target", 200, "{\"data\":[{\"id\":\"a\"}]}");

    assertThatThrownBy(() -> catalog.list(Protocol.OPENAI, base + "/moved", "secret")).hasMessageContaining("HTTP 307");
    assertThat(seen.get()).isNull();
  }

  @Test
  void refusesOversizedAnswersAndOtherSchemes() {
    respond("/big/models", 200, "x".repeat(ModelCatalogService.MAX_BYTES + 1));

    assertThatThrownBy(() -> catalog.list(Protocol.OPENAI, base + "/big", null)).isInstanceOf(IllegalArgumentException.class);
    for (String url : new String[] {"file:///etc", "models.example.com", "http://user:pw@host/v1", ""})
      assertThatThrownBy(() -> catalog.list(Protocol.OPENAI, url, null)).hasMessage("Enter an http(s) endpoint URL first");
  }
}
