package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tech.wenisch.contextcrate.answer.AnswerGenerationProvider;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.service.CrateService;

/** How facts replace, keep and flag each other, through the real store path with a fake answer model. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:memory-fact-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/it-data-memory-fact/artifacts",
      "contextcrate.index.path=target/it-data-memory-fact/index",
      "contextcrate.embeddings.enabled=false",
      // The sweep is called by the tests.
      "contextcrate.memory.fact-poll-ms=3600000"
    })
@ActiveProfiles("test")
class MemoryFactServiceTest {
  @Autowired MemoryService memory;
  @Autowired CrateService crates;
  @Autowired MemorySettingsService settings;
  @Autowired MemoryStructureService structure;
  @Autowired FactComparisonJob job;
  @Autowired JdbcTemplate jdbc;
  @MockitoBean AnswerGenerationProvider llm;
  UUID crateId;

  @BeforeEach
  void setUp() {
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
    jdbc.update("update memory_fact set compared = true");
    crateId = crates.create("Memory", null, null, Crate.Kind.MEMORY).getId();
    settings.updateWaitForStore(crateId, true);
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  private static MemoryExtractionService.FactInput fact(String field, String value) {
    return new MemoryExtractionService.FactInput("user", field, value, "", "current");
  }

  private static MemoryExtractionService.FactInput loose(String statement) {
    return new MemoryExtractionService.FactInput("user", "", "", statement, "current");
  }

  private MemoryService.StoreResult store(String content, MemoryExtractionService.FactInput... stated) {
    return memory.store(crateId,
        new MemoryService.StoreRequest(content, null, "user", null, null, null, List.of(), List.of(stated)));
  }

  @Test
  void aStoreThatDoesNotWaitReadsNamesAndFactsFromTheQueue() throws Exception {
    settings.updateWaitForStore(crateId, false);

    var stored = memory.store(crateId, new MemoryService.StoreRequest("I live in Berlin, as Anna does", null, "user", null,
        null, null, List.of(new EntityResolutionService.EntityInput("Anna", "PERSON", "a friend")),
        List.of(fact("residence", "Berlin"))));

    assertThat(stored.entities()).isEmpty();
    assertThat(memory.get(crateId, stored.id()).content()).isEqualTo("I live in Berlin, as Anna does");
    long until = System.nanoTime() + java.time.Duration.ofSeconds(20).toNanos();
    while (mine().isEmpty() && System.nanoTime() < until) Thread.sleep(50);
    assertThat(mine()).singleElement().satisfies(f -> assertThat(f.value()).isEqualTo("Berlin"));
    assertThat(memory.entitiesOf(crateId, stored.id())).extracting(EntityResolutionService.Resolved::name).contains("Anna");
  }

  private List<MemoryFactService.Fact> mine() {
    return memory.factsAbout(crateId, "user");
  }

  private void model(String reply) throws Exception {
    when(llm.available()).thenReturn(true);
    when(llm.complete(anyList(), anyDouble())).thenReturn(reply);
  }

  private static String verdict(String value) {
    return "{\"verdicts\":[{\"fact\":1,\"verdict\":\"" + value + "\"}]}";
  }

  @Test
  void aSingleValueFieldMovesTheOldValueToHistory() {
    store("I work at Acme", fact("employer", "Acme"));
    var second = store("I work at Corvus", fact("employer", "Corvus"));

    assertThat(mine()).extracting(MemoryFactService.Fact::value, MemoryFactService.Fact::status)
        .containsExactly(tuple("Acme", "outdated"), tuple("Corvus", "current"));
    assertThat(second.conflicts()).isEmpty();
    assertThat(mine().getFirst().replacedBy()).isEqualTo(mine().getLast().id());
  }

  @Test
  void repeatingAFactOrAnOldEntryChangesNothing() {
    var first = store("I work at Acme", fact("employer", "Acme"));
    store("Still at ACME", fact("employer", "ACME"));
    store("I work at Corvus", fact("employer", "Corvus"));
    var repeated = store("I work at Acme", fact("employer", "Acme"));

    assertThat(repeated.id()).isEqualTo(first.id());
    assertThat(mine()).extracting(MemoryFactService.Fact::value, MemoryFactService.Fact::status)
        .containsExactly(tuple("Acme", "outdated"), tuple("Corvus", "current"));
    assertThat(mine().getFirst().sources()).hasSize(2);
  }

  @Test
  void thePastAndTheEndOfSomething() {
    store("I work at Corvus", fact("employer", "Corvus"));
    store("I used to work at Acme", new MemoryExtractionService.FactInput("user", "employer", "Acme", "", "past"));
    assertThat(mine()).extracting(MemoryFactService.Fact::value, MemoryFactService.Fact::status)
        .containsExactly(tuple("Corvus", "current"), tuple("Acme", "outdated"));

    var left = store("I left Corvus", new MemoryExtractionService.FactInput("user", "employer", "Corvus", "", "ended"));
    assertThat(mine()).extracting(MemoryFactService.Fact::status).containsOnly("outdated");

    // Forgetting that entry brings the closed value back.
    try {
      memory.forget(crateId, left.id());
    } catch (Exception e) {
      throw new AssertionError(e);
    }
    assertThat(mine()).extracting(MemoryFactService.Fact::value, MemoryFactService.Fact::status)
        .containsExactly(tuple("Corvus", "current"), tuple("Acme", "outdated"));
  }

  @Test
  void aFlaggedFieldAsksAndTheAnswerSettlesIt() {
    store("I am vegetarian", fact("diet", "vegetarian"));
    var second = store("Give me a steak recipe", fact("diet", "eats meat"));

    assertThat(second.conflicts()).hasSize(1);
    assertThat(mine()).extracting(MemoryFactService.Fact::status).containsOnly("disputed");
    var conflict = second.conflicts().getFirst();
    var winner = conflict.first().value().equals("vegetarian") ? conflict.first() : conflict.second();

    memory.resolveConflict(crateId, conflict.id(), winner.id(), false);
    assertThat(memory.resolveConflict(crateId, conflict.id(), null, true).status()).isEqualTo("resolved");

    assertThat(mine()).extracting(MemoryFactService.Fact::value, MemoryFactService.Fact::status)
        .containsExactly(tuple("vegetarian", "current"), tuple("eats meat", "outdated"));
    assertThat(memory.openConflicts(crateId)).isEmpty();
  }

  @Test
  void bothCanBeTrue() {
    store("I am vegetarian", fact("diet", "vegetarian"));
    var conflict = store("I eat fish", fact("diet", "pescatarian")).conflicts().getFirst();

    memory.resolveConflict(crateId, conflict.id(), null, true);

    assertThat(mine()).extracting(MemoryFactService.Fact::status).containsExactly("current", "current");
  }

  @Test
  void aKeptFieldShowsTheFormerValueOnRecall() {
    var first = store("I am single", fact("relationship_status", "single"));
    store("I got married", fact("relationship_status", "married"));

    var knowledge = memory.factsFor(crateId, List.of(first.id()), null);

    assertThat(knowledge.block()).contains("relationship status married (formerly single)");
    assertThat(knowledge.notes().get(first.id())).contains("relationship status is now married");
  }

  @Test
  void ownersChooseTheFieldsAndPolicies() {
    structure.save(crateId, List.of(new MemoryStructureService.Type("USER", "User", null,
        List.of(new MemoryStructureService.Field("", "Favourite editor", "flag")))));
    store("I use vim", fact("favourite_editor", "vim"));
    assertThat(store("I use emacs", fact("favourite_editor", "emacs")).conflicts()).hasSize(1);
    assertThatThrownBy(() -> structure.save(crateId, List.of(new MemoryStructureService.Type("USER", "User", null,
        List.of(new MemoryStructureService.Field("x", "X", "guess"))))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void forgettingTheNewerFactRestoresTheOlder() throws Exception {
    store("I work at Acme", fact("employer", "Acme"));
    var corvus = store("I work at Corvus", fact("employer", "Corvus"));

    memory.forget(crateId, corvus.id());

    assertThat(mine()).extracting(MemoryFactService.Fact::value, MemoryFactService.Fact::status)
        .containsExactly(tuple("Acme", "current"));
  }

  @Test
  void factsAboutAPendingNameWaitForTheAnswer() {
    var anna = new EntityResolutionService.EntityInput("Anna Müller", "PERSON", null);
    var first = memory.store(crateId, new MemoryService.StoreRequest("Anna Müller is at Acme", null, null, null, null,
        null, List.of(anna), List.of(new MemoryExtractionService.FactInput("Anna Müller", "employer", "Acme", "", ""))));
    var second = memory.store(crateId, new MemoryService.StoreRequest("Anna moved to Corvus", null, null, null, null,
        null, List.of(), List.of(new MemoryExtractionService.FactInput("Anna", "employer", "Corvus", "", ""))));
    assertThat(memory.factsAbout(crateId, "Anna Müller")).extracting(MemoryFactService.Fact::value)
        .containsExactly("Acme");

    memory.resolveEntity(crateId, second.entities().getFirst().mentionId(), first.entities().getFirst().entityId(), false);

    assertThat(memory.factsAbout(crateId, "Anna")).extracting(MemoryFactService.Fact::value, MemoryFactService.Fact::status)
        .containsExactly(tuple("Acme", "outdated"), tuple("Corvus", "current"));
  }

  @Test
  void theModelReadsNamesAndFactsInOneCall() throws Exception {
    model("{\"entities\":[],\"facts\":[{\"subject\":\"user\",\"field\":\"residence\",\"value\":\"Berlin\","
        + "\"statement\":\"The user lives in Berlin.\",\"time\":\"current\"}]}");

    memory.store(crateId, new MemoryService.StoreRequest("I live in Berlin"));
    memory.store(crateId, new MemoryService.StoreRequest("I live in Berlin"));

    assertThat(mine()).extracting(MemoryFactService.Fact::value).containsExactly("Berlin");
    verify(llm, times(1)).complete(anyList(), anyDouble());
  }

  @Test
  void aBrokenModelIsRetriedByTheNextCall() throws Exception {
    model("no json");
    memory.store(crateId, new MemoryService.StoreRequest("I live in Rome"));
    assertThat(mine()).isEmpty();

    model("{\"entities\":[],\"facts\":[{\"subject\":\"user\",\"field\":\"residence\",\"value\":\"Rome\"}]}");
    memory.store(crateId, new MemoryService.StoreRequest("I live in Rome"));
    assertThat(mine()).extracting(MemoryFactService.Fact::value).containsExactly("Rome");
  }

  @Test
  void theTokenWindowKeepsATenthForTheFacts() throws Exception {
    settings.updateMode(crateId, "token-budget", 6);
    settings.updateTokens(crateId, 200, "o200k_base");
    for (int i = 0; i < 12; i++) store("note " + i + " " + "word ".repeat(20), fact("employer", "Company " + i));

    var recalled = memory.recallFor(crateId, null, 8, null, null);
    var knowledge = memory.factsFor(crateId, recalled.entries().stream().map(m -> m.entry().id()).toList(), null);

    assertThat(recalled.window().budget()).isEqualTo(200);
    assertThat(recalled.window().used()).isLessThanOrEqualTo(180);
    assertThat(knowledge.tokens()).isPositive().isLessThanOrEqualTo(20);
  }

  @Test
  void switchedOffKeepsNoFacts() {
    settings.updateFacts(crateId, false);
    store("I work at Acme", fact("employer", "Acme"));
    assertThat(mine()).isEmpty();
  }

  @Test
  void parallelWritesToOneFieldLeaveOneCurrentValue() throws Exception {
    SecurityContext context = SecurityContextHolder.getContext();
    try (var pool = Executors.newFixedThreadPool(4)) {
      var tasks = IntStream.range(0, 6).mapToObj(i -> pool.submit(() -> {
        SecurityContextHolder.setContext(context);
        return store("I work at company " + i, fact("employer", "Company " + i));
      })).toList();
      for (var task : tasks) task.get();
    }

    assertThat(mine()).filteredOn(f -> f.status().equals("current")).hasSize(1);
    assertThat(mine()).hasSize(6);
  }

  @Test
  void looseFactsAreComparedInTheBackground() throws Exception {
    store("a", loose("The user likes long walks."));
    model(verdict("contradicts"));
    store("b", loose("The user hates walking."));

    job.sweep();

    assertThat(memory.openConflicts(crateId)).hasSize(1);
    var conflict = memory.openConflicts(crateId).getFirst();
    memory.resolveConflict(crateId, conflict.id(), null, true);
    jdbc.update("update memory_fact set compared = false, claimed_at = null where crate_id = ?", crateId);
    job.sweep();
    assertThat(memory.openConflicts(crateId)).as("a resolved pair is not asked about again").isEmpty();
  }

  @Test
  void looseFactsAreMergedUpdatedOrLeftAlone() throws Exception {
    store("a", loose("The project ships in May."));
    store("b", loose("The launch date of the project is May."));
    model(verdict("same"));
    job.sweep();
    assertThat(mine()).singleElement().satisfies(f -> assertThat(f.sources()).hasSize(2));

    model(verdict("update"));
    store("c", loose("The project ships in June."));
    job.sweep();
    assertThat(mine()).extracting(MemoryFactService.Fact::status).containsExactly("outdated", "current");

    model(verdict("maybe"));
    store("d", loose("The user has a dog."));
    job.sweep();
    assertThat(mine()).extracting(MemoryFactService.Fact::status).containsExactly("outdated", "current", "current");
  }
}
