package tech.wenisch.contextcrate.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tech.wenisch.contextcrate.config.ContextCrateProperties;

class S3ArtifactStoreWiringTest {

  /** The class has two constructors, so Spring has to be told which one builds the bean. */
  @Test
  void springCreatesTheInstallationStoreWhenTheBackendIsS3() throws Exception {
    HttpServer s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s3.createContext("/", exchange -> {
      exchange.sendResponseHeaders(200, -1);
      exchange.close();
    });
    s3.start();
    System.setProperty("aws.accessKeyId", "test");
    System.setProperty("aws.secretAccessKey", "test");
    try {
      ContextCrateProperties properties = mock(ContextCrateProperties.class, org.mockito.Answers.RETURNS_DEEP_STUBS);
      when(properties.artifacts().endpoint()).thenReturn("http://127.0.0.1:" + s3.getAddress().getPort());
      when(properties.artifacts().bucket()).thenReturn("contextcrate");
      when(properties.artifacts().region()).thenReturn("us-east-1");
      when(properties.artifacts().prefix()).thenReturn("");

      new ApplicationContextRunner()
          .withPropertyValues("contextcrate.artifacts.backend=s3")
          .withBean(ContextCrateProperties.class, () -> properties)
          .withUserConfiguration(S3ArtifactStore.class)
          .run(context -> assertThat(context).hasSingleBean(S3ArtifactStore.class));
    } finally {
      System.clearProperty("aws.accessKeyId");
      System.clearProperty("aws.secretAccessKey");
      s3.stop(0);
    }
  }
}
