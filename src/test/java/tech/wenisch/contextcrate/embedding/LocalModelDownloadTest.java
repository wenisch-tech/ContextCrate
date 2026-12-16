package tech.wenisch.contextcrate.embedding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;

/** Model hosts answer with a redirect to the file, which the download has to follow. */
class LocalModelDownloadTest {
  @TempDir Path cache;

  @Test
  void usingAModelThatIsNotThereNeverDownloadsIt() throws Exception {
    var requests = new java.util.concurrent.atomic.AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      requests.incrementAndGet();
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
    });
    server.start();
    try {
      var config = mock(RuntimeProviderSettings.Embedding.class);
      when(config.localModelId()).thenReturn("org/model");
      when(config.localRevision()).thenReturn("main");
      when(config.localCachePath()).thenReturn(cache);
      when(config.localDownloadUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort() + "/model");
      var settings = mock(RuntimeProviderSettings.class);
      when(settings.effectiveEmbedding()).thenReturn(config);
      var provider = new LocalOnnxEmbeddingProvider(settings);

      assertThat(provider.installed(config)).isFalse();
      assertThat(provider.available()).isFalse();
      assertThat(catchThrowable(() -> provider.embedQueries(java.util.List.of("question"))))
          .hasMessageContaining("not downloaded");
      assertThat(requests).hasValue(0);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void followsRedirects() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/model", exchange -> {
      exchange.getResponseHeaders().set("Location", exchange.getRequestURI().getPath().replaceFirst("/model", "/files"));
      exchange.sendResponseHeaders(307, -1);
      exchange.close();
    });
    server.createContext("/files", exchange -> {
      byte[] body = "not a real model".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
    try {
      var config = mock(RuntimeProviderSettings.Embedding.class);
      when(config.localModelId()).thenReturn("org/model");
      when(config.localRevision()).thenReturn("main");
      when(config.localCachePath()).thenReturn(cache);
      when(config.localDownloadUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort() + "/model");
      var settings = mock(RuntimeProviderSettings.class);
      when(settings.effectiveEmbedding()).thenReturn(config);

      // Loading the fake files fails afterwards; only the download is under test.
      catchThrowable(() -> new LocalOnnxEmbeddingProvider(settings).downloadModel());

      Path root = cache.resolve("org_model/main");
      for (String file : new String[] {"tokenizer.json", "config.json", "onnx/model_quantized.onnx"})
        assertThat(Files.readString(root.resolve(file))).isEqualTo("not a real model");
    } finally {
      server.stop(0);
    }
  }
}
