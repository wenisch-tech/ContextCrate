package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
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
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.service.CrateService;

/** Sessions and the summary memory against the real schema, with a stub in place of the summary model. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:memory-summary-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/it-data-memory-summary/artifacts",
      "contextcrate.index.path=target/it-data-memory-summary/index",
      "contextcrate.embeddings.enabled=false"
    })
@ActiveProfiles("test")
class MemorySummaryTest {
  static final String GOOD = "## Facts\n- the deploy is on Tuesday\n## Decisions\n- none\n## Open questions\n- who approves?";

  @Autowired MemoryService memory;
  @Autowired CrateService crates;
  @Autowired JdbcTemplate jdbc;
  @Autowired RagSettingsService rag;
  @Autowired MemorySummarySettingsService summarySettings;
  UUID crateId;
  final List<String> inputs = new ArrayList<>();
  String reply = GOOD;
  MemorySummaryService summaries;

  @BeforeEach
  void setUp() {
    admin();
    crateId = crates.create("Memory", null, null, Crate.Kind.MEMORY).getId();
    SummaryModel stub = new SummaryModel() {
      @Override public String complete(UUID crate, String system, String user) {
        inputs.add(user);
        if (reply == null) throw new IllegalStateException("model down");
        return reply;
      }
      @Override public String name(UUID crate) { return "stub"; }
    };
    summaries = new MemorySummaryService(jdbc, rag, summarySettings, stub, Runnable::run);
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  private void admin() {
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
  }

  private MemoryService.StoreResult store(String text, String role, String session) {
    return memory.store(crateId, new MemoryService.StoreRequest(text, session, role, List.of(), null, null));
  }

  private void enable(String mode, int trigger, boolean sessions) {
    rag.updateMemory(crateId, mode, 6);
    rag.updateMemorySessions(crateId, sessions);
    summarySettings.update(crateId, true, trigger);
  }

  @Test
  void theBufferIsFoldedIntoAStructuredSummaryAndRecallReturnsSummaryPlusNewerEntries() throws Exception {
    rag.updateMemory(crateId, "full", 6);
    for (int i = 1; i <= 3; i++) store("message " + i, i % 2 == 1 ? "user" : "assistant", null);
    summarySettings.update(crateId, true, 4);

    summaries.onStored(crateId, null);
    assertThat(inputs).as("below the trigger").isEmpty();

    // The real service in the context would also react to this store and race with the stub-driven one.
    summarySettings.update(crateId, false, 4);
    store("message 4", "user", null);
    summarySettings.update(crateId, true, 4);
    summaries.onStored(crateId, null);

    assertThat(inputs).hasSize(1);
    assertThat(inputs.getFirst()).contains("CURRENT SUMMARY:\n(empty)").contains("[user]\nmessage 1").contains("[assistant]\nmessage 2")
        .contains("message 4");
    var first = memory.recallFor(crateId, null, 8, null, null);
    assertThat(first.summary()).isEqualTo(GOOD);
    assertThat(first.entries()).as("the buffer was emptied").isEmpty();

    store("message 5", "user", null);
    var second = memory.recallFor(crateId, null, 8, null, null);
    assertThat(second.summary()).isEqualTo(GOOD);
    assertThat(second.entries()).extracting(m -> m.entry().content()).containsExactly("message 5");
    assertThat(memory.list(crateId, 50, 0, false).total()).as("the raw log is untouched").isEqualTo(5);

    for (int i = 6; i <= 8; i++) store("message " + i, "user", null);
    summaries.onStored(crateId, null);
    assertThat(inputs).hasSize(2);
    assertThat(inputs.get(1)).contains("CURRENT SUMMARY:\n" + GOOD).contains("message 5").doesNotContain("message 4");
  }

  @Test
  void aBadOrMissingModelReplyKeepsTheOldStateAndNeverFailsAStore() throws Exception {
    rag.updateMemory(crateId, "last-k", 6);
    summarySettings.update(crateId, true, 2);
    store("one", "user", null);
    store("two", "user", null);

    reply = "just some prose";
    assertThat(summaries.update(crateId, "")).isFalse();
    reply = null;
    assertThat(summaries.update(crateId, "")).isFalse();

    var snapshot = summaries.snapshot(crateId, "");
    assertThat(snapshot.summary()).isNull();
    assertThat(snapshot.error()).contains("model failed");
    assertThat(memory.recallFor(crateId, null, 8, null, null).entries()).hasSize(2);

    reply = GOOD;
    assertThat(summaries.update(crateId, "")).isTrue();
    assertThat(summaries.snapshot(crateId, "").error()).isNull();
  }

  @Test
  void smartModeNeverSummarises() {
    rag.updateMemory(crateId, "smart", 6);
    summarySettings.update(crateId, true, 2);
    store("one", "user", null);
    store("two", "user", null);

    summaries.onStored(crateId, null);

    assertThat(inputs).isEmpty();
    assertThat(summaries.active(crateId)).isFalse();
  }

  @Test
  void sessionsAreCreatedReusedAndKeepTheirOwnSummaryAndEntries() throws Exception {
    enable("full", 2, true);

    var first = store("hello", "user", null);
    assertThat(first.sessionCreated()).isTrue();
    assertThat(first.sessionId()).startsWith("sess-");
    var second = store("hi", "assistant", first.sessionId());
    assertThat(second.sessionCreated()).isFalse();
    assertThat(second.sessionId()).isEqualTo(first.sessionId());
    store("other 1", "user", "other");
    store("other 2", "user", "other");

    assertThat(summaries.update(crateId, first.sessionId())).isTrue();
    assertThat(inputs.getFirst()).contains("hello").contains("hi").doesNotContain("other 1");

    var mine = memory.recallFor(crateId, null, 8, null, first.sessionId());
    assertThat(mine.summary()).isEqualTo(GOOD);
    assertThat(mine.entries()).isEmpty();
    var theirs = memory.recallFor(crateId, null, 8, null, "other");
    assertThat(theirs.summary()).isNull();
    assertThat(theirs.entries()).extracting(m -> m.entry().content()).containsExactly("other 2", "other 1");
    assertThat(memory.recallFor(crateId, null, 8, null, null).entries()).as("no id: the whole crate").hasSize(4);

    assertThat(memory.list(crateId, 10, 0, false, "other").total()).isEqualTo(2);
    var overview = memory.sessions(crateId);
    assertThat(overview).extracting(MemoryService.SessionInfo::sessionId).containsExactlyInAnyOrder(first.sessionId(), "other");
    assertThat(overview.stream().filter(s -> s.sessionId().equals(first.sessionId())).findFirst().orElseThrow().summarized()).isTrue();
  }

  @Test
  void withoutSessionsNoIdIsCreatedButASuppliedOneIsKept() {
    var created = store("hello", "user", null);
    assertThat(created.sessionId()).isNull();
    assertThat(created.sessionCreated()).isFalse();

    store("with id", "user", "mine");
    assertThat(memory.list(crateId, 10, 0, false, "mine").total()).isEqualTo(1);
  }

  @Test
  void theSummaryOutputIsValidatedForItsStructure() {
    assertThat(MemorySummaryService.clean("```markdown\n" + GOOD + "\n```")).isEqualTo(GOOD);
    assertThat(MemorySummaryService.clean("## Facts\n- a\n## Decisions\n- b")).isNull();
    assertThat(MemorySummaryService.clean("## Decisions\n- b\n## Facts\n- a\n## Open questions\n- c")).isNull();
    assertThat(MemorySummaryService.clean(GOOD + "x".repeat(MemorySummaryService.MAX_SUMMARY_CHARACTERS))).isNull();
    assertThat(MemorySummaryService.clean(null)).isNull();
  }
}
