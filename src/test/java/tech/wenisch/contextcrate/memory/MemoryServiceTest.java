package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.security.ApiKeyPrincipal;
import tech.wenisch.contextcrate.service.CrateService;

/** Store, read, browse, search and forget against the real schema, queue, indexer and Lucene index. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:memory-service-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/it-data-memory/artifacts",
      "contextcrate.index.path=target/it-data-memory/index",
      "contextcrate.embeddings.enabled=false",
      "contextcrate.memory.max-entry-characters=10000"
    })
@ActiveProfiles("test")
class MemoryServiceTest {
  @Autowired MemoryService memory;
  @Autowired CrateService crates;
  @Autowired JdbcTemplate jdbc;
  UUID crateId;

  @BeforeEach
  void setUp() {
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
    crateId = crates.create("Memory", null, null, Crate.Kind.MEMORY).getId();
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  private void useKey(UUID crate, CrateMember.Role role) {
    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
        new ApiKeyPrincipal("api-key:agent", null, crate, role), "token", AuthorityUtils.createAuthorityList("ROLE_CRATE_KEY")));
  }

  private long count(String table) {
    return jdbc.queryForObject("select count(*) from " + table + " where crate_id = ?", Long.class, crateId);
  }

  @Autowired tech.wenisch.contextcrate.answer.RagSettingsService ragSettings;

  @Test
  void memoryModeDecidesWhatRecallReturns() throws Exception {
    useKey(crateId, CrateMember.Role.EDITOR);
    for (int i = 1; i <= 10; i++) memory.store(crateId, new MemoryService.StoreRequest("entry number " + i));

    assertThat(memory.recallMode(crateId)).isEqualTo("smart");
    assertThat(ragSettings.current(crateId).getMemoryLastK()).isEqualTo(6);

    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
        jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class), null,
        AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
    ragSettings.updateMemory(crateId, "last-k", 3);
    useKey(crateId, CrateMember.Role.VIEWER);
    assertThat(memory.recall(crateId, null, 8, null)).extracting(m -> m.entry().content())
        .containsExactly("entry number 10", "entry number 9", "entry number 8");

    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
        jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class), null,
        AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
    ragSettings.updateMemory(crateId, "full", 3);
    useKey(crateId, CrateMember.Role.VIEWER);
    assertThat(memory.recall(crateId, "", 8, null)).hasSize(10);

    assertThatThrownBy(() -> ragSettings.updateMemory(crateId, "nonsense", 3)).isInstanceOf(IllegalArgumentException.class);
    ragSettings.updateMemory(crateId, "last-k", 1000);
    assertThat(ragSettings.current(crateId).getMemoryLastK()).isEqualTo(100);
  }

  @Test
  void storesVerbatimAndIsSearchableAtOnce() throws Exception {
    useKey(crateId, CrateMember.Role.EDITOR);
    String text = "  Decision: the deploy window is Tuesday.\n\n  Keep the indentation.  \n";

    var stored = memory.store(crateId, new MemoryService.StoreRequest(text, "s1", "user", List.of("ops"), null, "2026-01-02T03:04:05Z"));

    assertThat(stored.indexed()).isTrue();
    var entry = memory.get(crateId, stored.id());
    assertThat(entry.content()).isEqualTo(text);
    assertThat(entry.createdAt()).isEqualTo(stored.createdAt());
    assertThat(entry.sessionId()).isEqualTo("s1");
    assertThat(entry.role()).isEqualTo("user");
    assertThat(entry.tags()).containsExactly("ops");
    assertThat(entry.writtenBy()).isEqualTo("api-key:agent");
    assertThat(memory.recall(crateId, "deploy window", 5, null)).singleElement()
        .satisfies(match -> assertThat(match.passage()).isEqualTo(text));
    for (String table : List.of("source", "ingestion_job", "ingestion_run", "source_item", "acquisition_record",
        "normalized_document", "document_chunk"))
      assertThat(count(table)).as(table).isEqualTo(1);
  }

  @Test
  void aLongEntryIsOneResult() throws Exception {
    String text = "The quarterly budget review covers travel and hardware. ".repeat(100);

    var stored = memory.store(crateId, new MemoryService.StoreRequest(text));

    assertThat(count("document_chunk")).isGreaterThan(1);
    assertThat(memory.recall(crateId, "budget review", 8, "lexical")).singleElement()
        .satisfies(match -> assertThat(match.entry().id()).isEqualTo(stored.id()));
    assertThat(memory.get(crateId, stored.id()).content()).isEqualTo(text);
  }

  @Test
  void listsWithTheTrueTotalInBothOrders() {
    var first = memory.store(crateId, new MemoryService.StoreRequest("first"));
    var second = memory.store(crateId, new MemoryService.StoreRequest("second"));
    var third = memory.store(crateId, new MemoryService.StoreRequest("third"));

    var newest = memory.list(crateId, 2, 0, true);
    assertThat(newest.total()).isEqualTo(3);
    assertThat(newest.entries()).extracting(MemoryService.Entry::id).containsExactly(third.id(), second.id());
    assertThat(memory.list(crateId, 2, 1, false).entries()).extracting(MemoryService.Entry::id)
        .containsExactly(second.id(), third.id());
    assertThat(first.id()).isNotEqualTo(second.id());
  }

  @Test
  void anIdempotencyKeyStoresOnceAndWorksAgainAfterForgetting() throws Exception {
    var request = new MemoryService.StoreRequest("only once", null, null, null, "retry-1", null);

    var first = memory.store(crateId, request);
    var again = memory.store(crateId, request);

    assertThat(again.id()).isEqualTo(first.id());
    assertThat(count("normalized_document")).isEqualTo(1);

    memory.forget(crateId, first.id());
    var restored = memory.store(crateId, request);

    assertThat(restored.id()).isEqualTo(first.id());
    assertThat(restored.indexed()).isTrue();
    assertThat(memory.recall(crateId, "only once", 5, "lexical")).hasSize(1);
  }

  @Test
  void forgetRemovesRowsAndIndexAndIsAudited() throws Exception {
    var stored = memory.store(crateId, new MemoryService.StoreRequest("the password is hunter2"));

    memory.forget(crateId, stored.id());

    assertThat(count("normalized_document")).isZero();
    assertThat(count("document_chunk")).isZero();
    assertThat(memory.recall(crateId, "password", 5, "lexical")).isEmpty();
    assertThat(jdbc.queryForObject("select count(*) from audit_log where crate_id = ? and action = 'MEMORY_FORGET'",
        Long.class, crateId)).isEqualTo(1);
    assertThatThrownBy(() -> memory.get(crateId, stored.id())).isInstanceOf(NoSuchElementException.class);
    assertThatThrownBy(() -> memory.forget(crateId, stored.id())).isInstanceOf(NoSuchElementException.class);
  }

  @Test
  void theSameContentIsStoredOncePerSessionAndRole() {
    var first = memory.store(crateId, new MemoryService.StoreRequest("same words"));
    var again = memory.store(crateId, new MemoryService.StoreRequest("same words"));
    var otherRole = memory.store(crateId, new MemoryService.StoreRequest("same words", null, "assistant", null, null, null));
    var otherSession = memory.store(crateId, new MemoryService.StoreRequest("same words", "s2", null, null, null, null));

    assertThat(again.id()).isEqualTo(first.id());
    assertThat(java.util.Set.of(first.id(), otherRole.id(), otherSession.id())).hasSize(3);
    assertThat(count("normalized_document")).isEqualTo(3);
  }

  @Test
  void aNewConversationMayRepeatWhatAnotherSaid() {
    ragSettings.updateMemorySessions(crateId, true);

    var first = memory.store(crateId, new MemoryService.StoreRequest("hello"));
    var other = memory.store(crateId, new MemoryService.StoreRequest("hello"));
    var retry = memory.store(crateId, new MemoryService.StoreRequest("hello", "s1", null, null, null, null));

    assertThat(other.id()).isNotEqualTo(first.id());
    assertThat(memory.store(crateId, new MemoryService.StoreRequest("hello", "s1", null, null, null, null)).id())
        .isEqualTo(retry.id());
  }

  @Test
  void rejectsEmptyAndOversizedContent() {
    assertThatThrownBy(() -> memory.store(crateId, new MemoryService.StoreRequest("  ")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> memory.store(crateId, new MemoryService.StoreRequest("x".repeat(10_001))))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("10000");
    assertThat(count("normalized_document")).isZero();
  }

  @Test
  void viewerKeysReadButDoNotWrite() throws Exception {
    var stored = memory.store(crateId, new MemoryService.StoreRequest("readable"));
    useKey(crateId, CrateMember.Role.VIEWER);

    assertThat(memory.get(crateId, stored.id()).content()).isEqualTo("readable");
    assertThat(memory.recall(crateId, "readable", 5, "lexical")).hasSize(1);
    assertThatThrownBy(() -> memory.store(crateId, new MemoryService.StoreRequest("no")))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> memory.forget(crateId, stored.id())).isInstanceOf(AccessDeniedException.class);

    useKey(UUID.randomUUID(), CrateMember.Role.EDITOR);
    assertThatThrownBy(() -> memory.get(crateId, stored.id())).isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void refusesADocumentCrate() {
    UUID documentCrate = crates.create("Documents", null).getId();

    assertThatThrownBy(() -> memory.store(documentCrate, new MemoryService.StoreRequest("no")))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("memory");
  }
}
