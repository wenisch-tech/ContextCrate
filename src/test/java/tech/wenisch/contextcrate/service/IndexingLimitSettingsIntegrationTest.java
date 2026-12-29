package tech.wenisch.contextcrate.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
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
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.backup.CratePortableService;
import tech.wenisch.contextcrate.domain.*;

/** The indexing request limit against the real schema: default, range, and how it survives duplication and backup. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:indexing-limit-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/it-data-indexing-limit/artifacts",
      "contextcrate.index.path=target/it-data-indexing-limit/index",
      "contextcrate.embeddings.enabled=false"
    })
@ActiveProfiles("test")
class IndexingLimitSettingsIntegrationTest {
  @Autowired CrateService crates;
  @Autowired CrateDuplicationService duplication;
  @Autowired CratePortableService portable;
  @Autowired RagSettingsService rag;
  @Autowired IndexingLimiter limiter;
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
  void aCrateStartsAtFourAndAcceptsOneToSixtyFour() {
    Crate crate = crates.create("Limit range", null, null, Crate.Kind.DOCUMENT);

    assertThat(rag.current(crate.getId()).getIndexingMaxParallelRequests()).isEqualTo(4);
    assertThatThrownBy(() -> rag.updateIndexingMaxParallelRequests(crate.getId(), 0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> rag.updateIndexingMaxParallelRequests(crate.getId(), 65)).isInstanceOf(IllegalArgumentException.class);
    assertThat(rag.updateIndexingMaxParallelRequests(crate.getId(), 64).getIndexingMaxParallelRequests()).isEqualTo(64);
    assertThat(limiter.<String, RuntimeException>call(crate.getId(), () -> "sent")).isEqualTo("sent");
  }

  @Test
  void duplicationAndBackupKeepTheLimit() throws Exception {
    Crate crate = crates.create("Limit copy", null, null, Crate.Kind.DOCUMENT);
    rag.updateIndexingMaxParallelRequests(crate.getId(), 9);

    Crate copy = duplication.duplicate(crate.getId(), "Limit copy 2", null, null);
    assertThat(rag.current(copy.getId()).getIndexingMaxParallelRequests()).isEqualTo(9);

    var bundle = Files.createTempFile("indexing-limit", ".zip");
    try {
      portable.exportTo(crate.getId(), bundle, false);
      UUID imported = portable.importFrom(bundle).crateId();
      assertThat(rag.current(imported).getIndexingMaxParallelRequests()).isEqualTo(9);
    } finally {
      Files.deleteIfExists(bundle);
    }
  }
}
