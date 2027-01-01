package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tech.wenisch.contextcrate.answer.AnswerGenerationProvider;
import tech.wenisch.contextcrate.backup.CratePortableService;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.service.CrateService;

/** Facts that connect records, and the different words a connection can be said in. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:memory-relations-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/it-data-memory-relations/artifacts",
      "contextcrate.index.path=target/it-data-memory-relations/index",
      "contextcrate.embeddings.enabled=false",
      "contextcrate.memory.fact-poll-ms=3600000"
    })
@ActiveProfiles("test")
class MemoryRelationsTest {
  @Autowired MemoryService memory;
  @Autowired CrateService crates;
  @Autowired MemorySettingsService settings;
  @Autowired MemoryStructureService structure;
  @Autowired MemoryFactService facts;
  @Autowired MemoryRecordService records;
  @Autowired PredicateResolutionService predicates;
  @Autowired CratePortableService portable;
  @Autowired JdbcTemplate jdbc;
  @MockitoBean AnswerGenerationProvider llm;
  UUID crateId;
  /** What was sent to the model to compare predicates. */
  final List<String> compared = new ArrayList<>();

  @BeforeEach
  void setUp() {
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
    crateId = crates.create("Memory", null, null, Crate.Kind.MEMORY).getId();
    settings.updateWaitForStore(crateId, true);
    // Names, facts and connections come from the calls, so that only predicate comparisons reach the model.
    settings.updateEntitySource(crateId, "agent");
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  private static EntityResolutionService.EntityInput person(String name) {
    return new EntityResolutionService.EntityInput(name, "PERSON", null);
  }

  private static EntityResolutionService.EntityInput company(String name) {
    return new EntityResolutionService.EntityInput(name, "ORGANIZATION", null);
  }

  private static MemoryExtractionService.FactInput triple(String subject, String predicate, String object) {
    return triple(subject, predicate, object, "current");
  }

  private static MemoryExtractionService.FactInput triple(String subject, String predicate, String object, String time) {
    return new MemoryExtractionService.FactInput(subject, "", "", "", time, predicate, object);
  }

  private MemoryService.StoreResult store(String content, List<EntityResolutionService.EntityInput> names,
      MemoryExtractionService.FactInput... stated) {
    return memory.store(crateId,
        new MemoryService.StoreRequest(content, null, "user", null, null, null, names, List.of(stated)));
  }

  private List<MemoryFactService.Fact> about(String name) {
    return memory.factsAbout(crateId, name);
  }

  private UUID record(String name) {
    return memory.entities(crateId).stream().filter(e -> e.name().equals(name)).findFirst().orElseThrow().id();
  }

  /** A model that gives {@code candidate} the verdict and every other candidate 'different'. */
  private void model(String candidate, String verdict) throws Exception {
    when(llm.available()).thenReturn(true);
    when(llm.complete(anyList(), anyDouble())).thenAnswer(call -> {
      List<AnswerGenerationProvider.Message> messages = call.getArgument(0);
      // Names that are already on record are the same ones.
      if (!messages.getFirst().content().equals(PredicateResolutionService.PROMPT))
        return "{\"verdicts\":[{\"candidate\":1,\"verdict\":\"same\"}]}";
      String input = messages.getLast().content();
      compared.add(input);
      var line = Pattern.compile("(?m)^(\\d+)\\. " + Pattern.quote(candidate) + "( \\(field\\))?$").matcher(input);
      return line.find() ? "{\"verdicts\":[{\"new\":1,\"candidate\":" + line.group(1) + ",\"verdict\":\"" + verdict + "\"}]}"
          : "{\"verdicts\":[]}";
    });
  }

  @Test
  void aValueThatNamesARecordIsLinkedToIt() {
    store("Anna works at Corvus", List.of(person("Anna"), company("Corvus")),
        new MemoryExtractionService.FactInput("Anna", "employer", "Corvus", "", "current"));

    assertThat(about("Anna")).singleElement().satisfies(f -> {
      assertThat(f.field()).isEqualTo("employer");
      assertThat(f.objectId()).isEqualTo(record("Corvus"));
    });
  }

  @Test
  void relationsHoldBesideEachOtherAndEndOneByOne() throws Exception {
    store("Anna works on Falcon", List.of(person("Anna")), triple("Anna", "works on", "Falcon"));
    var heron = store("Anna also works on Heron", List.of(person("Anna")), triple("Anna", "works on", "Heron"));
    store("Anna still works on Falcon", List.of(person("Anna")), triple("Anna", "Works On", "falcon"));

    assertThat(about("Anna")).extracting(MemoryFactService.Fact::predicate, MemoryFactService.Fact::object,
        MemoryFactService.Fact::status).containsExactly(tuple("works_on", "Falcon", "current"),
            tuple("works_on", "Heron", "current"));
    assertThat(about("Anna").getFirst().sources()).hasSize(2);
    assertThat(about("Anna").getFirst().objectId()).isEqualTo(record("Falcon"));
    assertThat(about("Anna").getFirst().statement()).isEqualTo("Anna works on Falcon");

    store("Anna left Falcon", List.of(), triple("Anna", "works on", "Falcon", "ended"));
    assertThat(about("Anna")).extracting(MemoryFactService.Fact::object, MemoryFactService.Fact::status)
        .containsExactly(tuple("Falcon", "outdated"), tuple("Heron", "current"));

    memory.forget(crateId, heron.id());
    assertThat(about("Anna")).extracting(MemoryFactService.Fact::object).containsExactly("Falcon");
  }

  @Test
  void aRecordThatIsOnlyAnObjectStaysWhileTheConnectionDoes() throws Exception {
    store("Anna works on Falcon", List.of(person("Anna")), triple("Anna", "works on", "Falcon"));
    UUID falcon = record("Falcon");
    UUID anna = record("Anna");
    facts.add(crateId, anna, "", "", "Anna is tall.", "test");
    var again = store("Falcon again", List.of(person("Anna")), triple("Anna", "works on", "Falcon"));
    assertThat(again.entities()).extracting(EntityResolutionService.Resolved::entityId).contains(falcon);
  }

  @Test
  void nothingIsConnectedToItself() {
    store("Corvus owns Corvus", List.of(company("Corvus")), triple("Corvus", "owns", "Corvus"));
    assertThat(about("Corvus")).isEmpty();
    store("Corvus owns itself", List.of(company("Corvus")),
        new MemoryExtractionService.FactInput("Corvus", "", "", "Corvus owns itself.", "current", "owns", "Corvus"));
    assertThat(about("Corvus")).singleElement().satisfies(f -> {
      assertThat(f.predicate()).isNull();
      assertThat(f.objectId()).isNull();
    });
  }

  @Test
  void pendingNamesAreConnectedWhenAnswered() {
    var first = store("Anna Müller is here", List.of(person("Anna Müller")));
    var asObject = store("Bob knows Anna", List.of(person("Bob")), triple("Bob", "knows", "Anna"));
    var asSubject = store("Anna works on Heron", List.of(), triple("Anna", "works on", "Heron"));
    assertThat(about("Bob")).singleElement().satisfies(f -> {
      assertThat(f.object()).isEqualTo("Anna");
      assertThat(f.objectId()).isNull();
    });

    UUID anna = first.entities().getFirst().entityId();
    var pending = asObject.entities().stream().filter(e -> "pending".equals(e.status())).findFirst().orElseThrow();
    memory.resolveEntity(crateId, pending.mentionId(), anna, false);
    asSubject.entities().stream().filter(e -> "pending".equals(e.status())).forEach(e -> {
      if (memory.pendingEntities(crateId).stream().anyMatch(p -> p.mentionId().equals(e.mentionId())))
        memory.resolveEntity(crateId, e.mentionId(), anna, false);
    });

    assertThat(about("Bob")).singleElement().satisfies(f -> {
      assertThat(f.objectId()).isEqualTo(anna);
      assertThat(f.object()).isEqualTo("Anna Müller");
    });
    assertThat(about("Anna Müller")).extracting(MemoryFactService.Fact::predicate, MemoryFactService.Fact::status)
        .containsExactly(tuple("works_on", "current"));
  }

  @Test
  void aMergeAlsoReachesWhatStillWaitedForAName() {
    var first = store("Anna Müller is here", List.of(person("Anna Müller")));
    store("Bob works on Falcon", List.of(person("Bob")), triple("Bob", "works on", "Falcon"));
    var waiting = store("Bob knows Anna", List.of(person("Bob")), triple("Bob", "knows", "Anna"));
    facts.mergePredicates(crateId, "knows", "works on", true);

    var pending = waiting.entities().stream().filter(e -> "pending".equals(e.status())).findFirst().orElseThrow();
    memory.resolveEntity(crateId, pending.mentionId(), first.entities().getFirst().entityId(), false);

    assertThat(about("Anna Müller")).extracting(MemoryFactService.Fact::predicate, MemoryFactService.Fact::object)
        .containsExactly(tuple("works_on", "Bob"));
  }

  @Test
  void anotherWordingBecomesTheSameConnection() throws Exception {
    store("Anna works at Corvus", List.of(person("Anna"), company("Corvus")),
        new MemoryExtractionService.FactInput("Anna", "employer", "Corvus", "", "current"));
    model("employer", "same");

    store("Anna ist bei Corvus angestellt", List.of(person("Anna")), triple("Anna", "ist angestellt bei", "Corvus"));
    store("Bob too", List.of(person("Bob")), triple("Bob", "ist angestellt bei", "Corvus"));

    assertThat(about("Anna")).singleElement().satisfies(f -> {
      assertThat(f.field()).isEqualTo("employer");
      assertThat(f.sources()).hasSize(2);
    });
    assertThat(about("Bob")).extracting(MemoryFactService.Fact::field).containsExactly("employer");
    assertThat(compared).as("a wording is compared once").hasSize(1);
  }

  /** A synonym is spelled nothing like the field it means, so spelling must not decide what the model gets to see. */
  @Test
  void everyFieldIsOfferedToTheModel() throws Exception {
    model("employer", "same");
    store("Anna", List.of(person("Anna"), company("Corvus")), triple("Anna", "ist angestellt bei", "Corvus"));

    var fields = structure.types(crateId).stream().flatMap(t -> t.fields().stream()).map(MemoryStructureService.Field::field)
        .distinct().toList();
    assertThat(fields).hasSizeGreaterThan(PredicateResolutionService.MAX_CANDIDATES);
    assertThat(compared.getFirst().lines().filter(line -> line.endsWith(" (field)"))).hasSize(fields.size());
    assertThat(about("Anna")).extracting(MemoryFactService.Fact::field).containsExactly("employer");
  }

  @Test
  void anInverseWordingSwapsSubjectAndObject() throws Exception {
    model("employer", "inverse");
    store("Corvus employs Anna", List.of(person("Anna"), company("Corvus")), triple("Corvus", "employs", "Anna"));

    assertThat(about("Anna")).singleElement().satisfies(f -> {
      assertThat(f.field()).isEqualTo("employer");
      assertThat(f.value()).isEqualTo("Corvus");
      assertThat(f.objectId()).isEqualTo(record("Corvus"));
    });
    assertThat(about("Corvus")).isEmpty();
  }

  @Test
  void anUnsureWordingIsAskedAboutAndTheAnswerMergesIt() {
    store("Anna works on Falcon", List.of(person("Anna")), triple("Anna", "works on", "Falcon"));
    assertThat(predicates.questions(crateId)).isEmpty();
    try {
      model("works on", "unsure");
    } catch (Exception e) {
      throw new AssertionError(e);
    }
    store("Bob develops Falcon", List.of(person("Bob")), triple("Bob", "develops", "Falcon"));
    store("Anna develops Falcon", List.of(person("Anna")), triple("Anna", "develops", "Falcon"));

    var question = predicates.questions(crateId).getFirst();
    assertThat(predicates.questions(crateId)).hasSize(1);
    assertThat(question.wording()).isEqualTo("develops");
    assertThat(question.candidate()).isEqualTo("works_on");
    assertThat(about("Bob")).extracting(MemoryFactService.Fact::predicate).containsExactly("develops");

    facts.answerPredicate(crateId, question.id(), "same");
    facts.answerPredicate(crateId, question.id(), "same");

    assertThat(predicates.questions(crateId)).isEmpty();
    assertThat(about("Bob")).extracting(MemoryFactService.Fact::predicate).containsExactly("works_on");
    assertThat(about("Anna")).singleElement().satisfies(f -> assertThat(f.sources()).hasSize(2));
    assertThat(predicates.list(crateId)).filteredOn(p -> p.key().equals("works_on")).singleElement()
        .satisfies(p -> assertThat(p.aliases()).extracting(PredicateResolutionService.AliasView::alias).containsExactly("develops"));
    assertThatThrownBy(() -> facts.answerPredicate(crateId, UUID.randomUUID(), "same"))
        .isInstanceOf(java.util.NoSuchElementException.class);
  }

  @Test
  void mergingAsksBeforeReplacingAConfirmedFact() {
    store("Anna", List.of(person("Anna"), company("Corvus"), company("Acme")));
    facts.connect(crateId, record("Anna"), "employer", record("Acme"), "", "test");
    store("Anna is hired by Corvus", List.of(person("Anna")), triple("Anna", "hired by", "Corvus"));

    facts.mergePredicates(crateId, "hired by", "employer", false);

    assertThat(memory.openConflicts(crateId)).hasSize(1);
    assertThat(about("Anna")).extracting(MemoryFactService.Fact::field).containsOnly("employer");
    assertThat(about("Anna")).extracting(MemoryFactService.Fact::status).containsOnly("disputed");
    assertThatThrownBy(() -> facts.mergePredicates(crateId, "employer", "residence", false))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void withoutAModelSimilarSpellingsAreAskedAbout() {
    store("Anna works on Falcon", List.of(person("Anna")), triple("Anna", "works on", "Falcon"));
    store("Bob works Heron", List.of(person("Bob")), triple("Bob", "works", "Heron"));

    assertThat(predicates.questions(crateId)).extracting(PredicateResolutionService.Question::candidate)
        .containsExactly("works_on");
    assertThat(about("Bob")).extracting(MemoryFactService.Fact::predicate).containsExactly("works");
  }

  @Test
  void aFailedComparisonNeverFailsTheStoreAndIsRepeated() throws Exception {
    store("Anna works on Falcon", List.of(person("Anna")), triple("Anna", "works on", "Falcon"));
    when(llm.available()).thenReturn(true);
    when(llm.complete(anyList(), anyDouble())).thenReturn("no json");
    store("Bob builds Falcon", List.of(person("Bob")), triple("Bob", "builds", "Falcon"));
    assertThat(about("Bob")).extracting(MemoryFactService.Fact::predicate).containsExactly("builds");

    model("works on", "same");
    store("Carl builds Falcon", List.of(person("Carl")), triple("Carl", "builds", "Falcon"));

    assertThat(about("Carl")).extracting(MemoryFactService.Fact::predicate).containsExactly("works_on");
    assertThat(about("Bob")).extracting(MemoryFactService.Fact::predicate).containsExactly("works_on");
  }

  @Test
  void switchedOffTheObjectIsAValueAndTurningItOnLinksIt() {
    settings.updateConnections(crateId, false, 2, 20);
    store("Anna works at Corvus", List.of(person("Anna"), company("Corvus")), triple("Anna", "employer", "Corvus"));
    assertThat(about("Anna")).singleElement().satisfies(f -> {
      assertThat(f.value()).isEqualTo("Corvus");
      assertThat(f.objectId()).isNull();
    });

    settings.updateConnections(crateId, true, 2, 20);
    facts.linkValues(crateId);

    assertThat(about("Anna")).singleElement().satisfies(f -> assertThat(f.objectId()).isEqualTo(record("Corvus")));
  }

  @Test
  void switchedOffARelationStaysASentence() {
    settings.updateConnections(crateId, false, 2, 20);
    store("Anna works on Falcon", List.of(person("Anna")), triple("Anna", "works on", "Falcon"));
    assertThat(about("Anna")).extracting(MemoryFactService.Fact::statement).containsExactly("Anna works on Falcon");
  }

  @Test
  void anOlderConfirmedFactDoesNotReplaceANewerOneWhenWordingsMerge() {
    store("Anna", List.of(person("Anna"), company("Corvus"), company("Acme")));
    facts.connect(crateId, record("Anna"), "hired by", record("Acme"), "", "test");
    store("Anna works at Corvus", List.of(person("Anna")), triple("Anna", "employer", "Corvus"));

    facts.mergePredicates(crateId, "hired by", "employer", false);

    assertThat(memory.openConflicts(crateId)).hasSize(1);
    assertThat(about("Anna")).extracting(MemoryFactService.Fact::status).containsOnly("disputed");
  }

  @Test
  void aRemovedFieldLeavesTheConnection() {
    store("Anna works at Corvus", List.of(person("Anna"), company("Corvus")), triple("Anna", "employer", "Corvus"));
    structure.save(crateId, structure.types(crateId).stream()
        .map(t -> new MemoryStructureService.Type(t.type(), t.label(), t.hint(),
            t.fields().stream().filter(f -> !f.field().equals("employer")).toList()))
        .toList());

    assertThat(about("Anna")).singleElement().satisfies(f -> {
      assertThat(f.field()).isNull();
      assertThat(f.predicate()).isEqualTo("employer");
      assertThat(f.objectId()).isEqualTo(record("Corvus"));
    });
  }

  @Test
  void aBackupKeepsConnectionsPendingOnesAndWordings() throws Exception {
    store("Anna Müller is here", List.of(person("Anna Müller")));
    store("Bob works on Falcon", List.of(person("Bob")), triple("Bob", "works on", "Falcon"));
    store("Bob works Heron", List.of(person("Bob")), triple("Bob", "works", "Heron"));
    store("Bob knows Anna", List.of(person("Bob")), triple("Bob", "knows", "Anna"));
    facts.mergePredicates(crateId, "knows", "works on", true);
    facts.removePredicateAlias(crateId, "nothing");

    var bundle = Files.createTempFile("relations", ".zip");
    try {
      portable.exportTo(crateId, bundle, false);
      UUID imported = portable.importFrom(bundle).crateId();

      assertThat(memory.factsAbout(imported, "Bob")).extracting(MemoryFactService.Fact::object,
          f -> f.objectId() != null).contains(tuple("Falcon", true), tuple("Heron", true), tuple("Anna", false));
      assertThat(predicates.questions(imported)).hasSameSizeAs(predicates.questions(crateId));
      assertThat(predicates.list(imported)).isEqualTo(predicates.list(crateId));
      assertThat(jdbc.queryForObject("select count(*) from memory_fact where crate_id = ? and object_mention_id is not null",
          Long.class, imported)).isEqualTo(1L);
    } finally {
      Files.deleteIfExists(bundle);
    }
  }

  @Test
  void theModelIsAskedToNameObjectsAndReusePredicates() throws Exception {
    settings.updateEntitySource(crateId, "server");
    store("x", List.of());
    var prompts = new ArrayList<Map.Entry<String, String>>();
    when(llm.available()).thenReturn(true);
    when(llm.complete(anyList(), anyDouble())).thenAnswer(call -> {
      List<AnswerGenerationProvider.Message> messages = call.getArgument(0);
      if (messages.getFirst().content().equals(PredicateResolutionService.PROMPT)) return "{\"verdicts\":[]}";
      if (messages.getLast().content().startsWith("NEW MENTION"))
        return "{\"verdicts\":[{\"candidate\":1,\"verdict\":\"same\"}]}";
      prompts.add(Map.entry(messages.getFirst().content(), messages.getLast().content()));
      return "{\"entities\":[{\"name\":\"Anna\",\"type\":\"PERSON\"}],\"facts\":[{\"subject\":\"Anna\",\"predicate\":\"works on\","
          + "\"object\":\"Falcon\",\"value\":\"Falcon\",\"statement\":\"Anna works on Falcon.\"}]}";
    });

    memory.store(crateId, new MemoryService.StoreRequest("Anna works on Falcon"));
    memory.store(crateId, new MemoryService.StoreRequest("Anna still works on Falcon"));

    assertThat(prompts.getFirst().getKey()).isEqualTo(MemoryExtractionService.RELATIONS_PROMPT)
        .contains("\"object\":").contains("PREDICATES");
    assertThat(prompts.getLast().getValue()).contains("PREDICATES: works on");
    assertThat(about("Anna")).singleElement().satisfies(f -> assertThat(f.objectId()).isEqualTo(record("Falcon")));
  }

  private MemoryFactService.Knowledge recalled(String query) {
    return memory.factsFor(crateId, List.of(), query);
  }

  private List<String> paths(String query) {
    return recalled(query).connections().stream().map(MemoryFactService.Connection::path).toList();
  }

  /** Anna - Corvus - Berlin - Germany, with what surrounds them. */
  private MemoryService.StoreResult world() {
    var anna = store("Anna works at Corvus", List.of(person("Anna"), company("Corvus")),
        triple("Anna", "employer", "Corvus"));
    store("Corvus sits in Berlin", List.of(company("Corvus")), triple("Corvus", "sits in", "Berlin"));
    store("Berlin is part of Germany", List.of(company("Berlin")), triple("Berlin", "part of", "Germany"));
    return anna;
  }

  @Test
  void recallFollowsConnectionsAsFarAsTheCrateSays() throws Exception {
    var anna = world();

    var two = recalled("Where is Anna's company?");
    assertThat(two.connections()).extracting(MemoryFactService.Connection::path)
        .containsExactly("Anna -employer-> Corvus -sits in-> Berlin");
    assertThat(two.connections().getFirst().sources()).hasSize(2).contains(anna.id());
    assertThat(two.block()).contains("Known connections:\n- Anna -employer-> Corvus -sits in-> Berlin")
        .as("a fact the path shows is not listed again").doesNotContain("- Anna: employer Corvus");

    settings.updateConnections(crateId, true, 1, 20);
    assertThat(paths("Where is Anna's company?")).containsExactly("Anna -employer-> Corvus");
    settings.updateConnections(crateId, true, 3, 20);
    assertThat(paths("Where is Anna's company?"))
        .containsExactly("Anna -employer-> Corvus -sits in-> Berlin -part of-> Germany");
    assertThat(memory.connections(crateId, "Anna", 1)).extracting(MemoryFactService.Connection::path)
        .containsExactly("Anna -employer-> Corvus");
    assertThatThrownBy(() -> memory.connections(crateId, "Anna", 9)).isInstanceOf(IllegalArgumentException.class);

    memory.forget(crateId, anna.id());
    assertThat(paths("Where is Anna's company?")).isEmpty();
  }

  @Test
  void incomingConnectionsAreReversedSiblingsJoinedAndCyclesEnd() {
    store("I know Anna", List.of(person("Anna")), triple("user", "knows", "Anna"));
    store("Anna works on Falcon", List.of(person("Anna")), triple("Anna", "works on", "Falcon"));
    store("Anna works on Heron", List.of(person("Anna")), triple("Anna", "works on", "Heron"));
    store("Falcon depends on Heron", List.of(), triple("Falcon", "depends on", "Heron"));
    settings.updateConnections(crateId, true, 5, 20);

    var lines = paths("What does Anna do?");

    assertThat(lines).contains("Anna <-knows- user");
    assertThat(lines).anySatisfy(line -> assertThat(line).contains("Falcon", "Heron"));
    assertThat(String.join("\n", lines).split("depends on", -1)).as("each connection once").hasSize(2);

    settings.updateConnections(crateId, true, 1, 20);
    assertThat(paths("What does Anna do?")).containsExactlyInAnyOrder("Anna <-knows- user", "Anna -works on-> Heron, Falcon");
  }

  @Test
  void theUserIsNotWalkedThroughAndAHubIsCut() {
    store("I know Anna", List.of(person("Anna")), triple("user", "knows", "Anna"));
    store("I know Bob", List.of(person("Bob")), triple("user", "knows", "Bob"));
    assertThat(paths("Tell me about Anna")).containsExactly("Anna <-knows- user");

    // Created by hand: names that look alike would otherwise wait for an answer.
    UUID hub = records.create(crateId, "Hub", "ORGANIZATION");
    for (int i = 0; i < 30; i++)
      facts.connect(crateId, hub, "owns", records.create(crateId, "Thing " + i, "OTHER"), "", "test");
    var line = paths("What is Hub?").getFirst();
    assertThat(line.split(", ")).hasSize(MemoryGraphService.MAX_EDGES_PER_RECORD);
  }

  @Test
  void theLineCountAndTheTokenWindowLimitTheConnections() {
    world();
    store("Bob works at Initech", List.of(person("Bob"), company("Initech")), triple("Bob", "employer", "Initech"));
    assertThat(paths("Anna and Bob")).hasSize(2);
    settings.updateConnections(crateId, true, 2, 1);
    assertThat(paths("Anna and Bob")).hasSize(1);
    assertThat(recalled("Anna and Bob").block()).as("what no line shows stays a fact").contains("employer");

    settings.updateConnections(crateId, true, 2, 20);
    settings.updateMode(crateId, "token-budget", 6);
    settings.updateTokens(crateId, 100, "o200k_base");
    assertThat(recalled("Anna and Bob").tokens()).isLessThanOrEqualTo(10);
  }

  @Test
  void withoutRelationsRecallHasNoConnections() {
    world();
    settings.updateConnections(crateId, false, 2, 20);
    assertThat(recalled("Anna").connections()).isEmpty();
    assertThat(recalled("Anna").block()).contains("- Anna: employer Corvus").doesNotContain("Known connections");
    assertThat(memory.connections(crateId, "Anna", null)).isEmpty();
  }
}
