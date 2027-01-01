package tech.wenisch.contextcrate.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import tech.wenisch.contextcrate.domain.ApiKey;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.repository.ApiKeyRepository;
import tech.wenisch.contextcrate.service.CrateService;
import tech.wenisch.contextcrate.storage.Hashing;

/** A real MCP client against the memory endpoint. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.url=jdbc:h2:mem:memory-transport;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "contextcrate.index.path=target/it-data-memory-transport/index",
    "contextcrate.embeddings.enabled=false"
})
class McpMemoryStreamableHttpTest {
  @LocalServerPort int port;
  @Autowired CrateService service;
  @Autowired JdbcTemplate jdbc;
  @Autowired ApiKeyRepository keys;

  private UUID crate(Crate.Kind kind) {
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
    try {
      return service.create("Crate " + UUID.randomUUID(), null, null, kind).getId();
    } finally {
      SecurityContextHolder.clearContext();
    }
  }

  private String key(UUID crateId, CrateMember.Role role) {
    String token = "cc_" + UUID.randomUUID();
    keys.save(new ApiKey(UUID.randomUUID(), "agent", token.substring(0, 12), Hashing.sha256(token),
        ApiKey.KeyType.CRATE, null, crateId, role));
    return token;
  }

  private McpSyncClient connect(String path, String token) {
    var transport = HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
        .endpoint(path)
        .requestBuilder(java.net.http.HttpRequest.newBuilder().header("Authorization", "Bearer " + token))
        .build();
    McpSyncClient client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(20)).build();
    client.initialize();
    return client;
  }

  private static McpSchema.CallToolResult call(McpSyncClient client, String tool, Map<String, Object> arguments) {
    return client.callTool(McpSchema.CallToolRequest.builder().name(tool).arguments(arguments).build());
  }

  private static void await(java.util.function.BooleanSupplier done) {
    long until = System.nanoTime() + java.time.Duration.ofSeconds(20).toNanos();
    while (!done.getAsBoolean()) {
      assertThat(System.nanoTime()).as("done in time").isLessThan(until);
      java.util.concurrent.locks.LockSupport.parkNanos(50_000_000);
    }
  }

  private static String text(McpSchema.CallToolResult result) {
    return ((McpSchema.TextContent) result.content().getFirst()).text();
  }

  @Test
  void anEditorStoresRecallsAndForgetsWhileAViewerOnlyReads() {
    UUID crateId = crate(Crate.Kind.MEMORY);
    String path = "/api/v1/crates/" + crateId + "/memory/mcp";
    try (var editor = connect(path, key(crateId, CrateMember.Role.EDITOR));
        var viewer = connect(path, key(crateId, CrateMember.Role.VIEWER))) {
      assertThat(editor.listTools().tools()).extracting(McpSchema.Tool::name).containsExactlyInAnyOrder(
          "memory_store", "memory_recall", "memory_get", "memory_list", "memory_forget",
          "memory_resolve_entity", "memory_resolve_conflict", "memory_facts");

      var stored = call(editor, "memory_store", Map.of("content", "The launch is on Friday."));
      assertThat(stored.isError()).isFalse();
      String id = String.valueOf(((Map<?, ?>) stored.structuredContent()).get("id"));

      // The store did not wait: the entry can be read at once and is found once the queue has indexed it.
      assertThat(((Map<?, ?>) stored.structuredContent()).get("indexed")).isEqualTo(false);
      await(() -> text(call(viewer, "memory_recall", Map.of("query", "launch"))).contains("The launch is on Friday."));
      assertThat(text(call(viewer, "memory_get", Map.of("id", id)))).contains("The launch is on Friday.");
      assertThat(text(call(viewer, "memory_list", Map.of()))).contains("Memory holds 1 entries");

      assertThat(call(viewer, "memory_store", Map.of("content", "no")).isError()).isTrue();
      assertThat(call(viewer, "memory_forget", Map.of("id", id)).isError()).isTrue();

      assertThat(call(editor, "memory_forget", Map.of("id", id)).isError()).isFalse();
      assertThat(call(editor, "memory_get", Map.of("id", id)).isError()).isTrue();
    }
  }

  @Test
  void aDocumentCrateIsRefusedOnTheMemoryEndpoint() {
    UUID crateId = crate(Crate.Kind.DOCUMENT);
    try (var client = connect("/api/v1/crates/" + crateId + "/memory/mcp", key(crateId, CrateMember.Role.EDITOR))) {
      var result = call(client, "memory_store", Map.of("content", "no"));

      assertThat(result.isError()).isTrue();
      assertThat(text(result)).contains("not an active agent memory crate");
    }
  }
}
