package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import tech.wenisch.contextcrate.backup.CratePortableService;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.service.*;

/** A memory crate against the real schema: kind, profile, and how it survives duplication and backup. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:memory-crate-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/it-data-memory-crate/artifacts",
      "contextcrate.index.path=target/it-data-memory-crate/index",
      "contextcrate.embeddings.enabled=false"
    })
@ActiveProfiles("test")
class MemoryCrateIntegrationTest {
  @Autowired CrateService crates;
  @Autowired CrateDuplicationService duplication;
  @Autowired CratePortableService portable;
  @Autowired SourceService sources;
  @Autowired CrateRepository repository;
  @Autowired JdbcTemplate jdbc;

  @BeforeEach
  void signIn() {
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void aMemoryCrateKeepsItsKindAndProfile() {
    Crate crate = crates.create("Memory", null, null, Crate.Kind.MEMORY);

    assertThat(repository.findById(crate.getId()).orElseThrow().getKind()).isEqualTo(Crate.Kind.MEMORY);
    Map<String, Object> rag = jdbc.queryForMap(
        "select retrieval_mode, image_indexing_enabled, graph_extraction_enabled, memory_strategy from crate_rag_settings where crate_id = ?",
        crate.getId());
    assertThat(rag).containsEntry("retrieval_mode", "hybrid").containsEntry("image_indexing_enabled", false)
        .containsEntry("graph_extraction_enabled", false).containsEntry("memory_strategy", "raw");
    assertThat(crates.create("Documents", null).getKind()).isEqualTo(Crate.Kind.DOCUMENT);
  }

  @Test
  void refusesDocumentSources() {
    Crate crate = crates.create("Memory", null, null, Crate.Kind.MEMORY);

    assertThatThrownBy(() -> sources.create(crate.getId(), "Site", null, ConnectorType.HTTPS,
        SourceConfiguration.https("https://example.test")))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("memory");
    assertThatThrownBy(() -> sources.create(crate.getId(), "Hidden", null, ConnectorType.MEMORY,
        SourceConfiguration.https("https://example.test")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void duplicationAndBackupKeepTheKind() throws Exception {
    Crate crate = crates.create("Memory", null, null, Crate.Kind.MEMORY);

    assertThat(duplication.duplicate(crate.getId(), "Copy", null, null).getKind()).isEqualTo(Crate.Kind.MEMORY);

    var bundle = Files.createTempFile("memory", ".zip");
    try {
      portable.exportTo(crate.getId(), bundle, false);
      UUID imported = portable.importFrom(bundle).crateId();
      assertThat(repository.findById(imported).orElseThrow().getKind()).isEqualTo(Crate.Kind.MEMORY);
    } finally {
      Files.deleteIfExists(bundle);
    }
  }
}
