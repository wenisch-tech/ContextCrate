package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.embedding.EmbeddingProvider;
import tech.wenisch.contextcrate.security.ApiKeyPrincipal;
import tech.wenisch.contextcrate.service.CrateService;

/** The structure, the hand edits of records and how recall finds a record. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:memory-record-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/it-data-memory-record/artifacts",
      "contextcrate.index.path=target/it-data-memory-record/index",
      "contextcrate.memory.fact-poll-ms=3600000"
    })
@ActiveProfiles("test")
class MemoryRecordTest {
  @Autowired tech.wenisch.contextcrate.memory.MemorySettingsService waiting;
  @Autowired MemoryService memory;
  @Autowired MemoryRecordService records;
  @Autowired MemoryRecordFinder finder;
  @Autowired CrateService crates;
  @Autowired JdbcTemplate jdbc;
  @MockitoBean EmbeddingProvider embeddings;
  UUID crateId;
  UUID user;

  @BeforeEach
  void setUp() {
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
    crateId = crates.create("Memory", null, null, Crate.Kind.MEMORY).getId();
    waiting.updateWaitForStore(crateId, true);
    user = records.records(crateId, "", "USER", "name").getFirst().id();
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  private MemoryService.StoreResult state(String subject, String field, String value, String time) {
    var entities = subject.equals("user") ? List.<EntityResolutionService.EntityInput>of()
        : List.of(new EntityResolutionService.EntityInput(subject, "PERSON", null));
    return memory.store(crateId, new MemoryService.StoreRequest(subject + " " + field + " " + value + " " + time, null, null,
        null, null, null, entities, List.of(new MemoryExtractionService.FactInput(subject, field, value, "", time))));
  }

  private MemoryFactService.Fact current(UUID record) {
    return records.card(crateId, record).current().getFirst();
  }

  private UUID person(String name) {
    return records.records(crateId, name, "PERSON", "name").getFirst().id();
  }

  @Test
  void aCrateStartsWithTheDefaultTypes() {
    assertThat(records.types(crateId)).extracting(MemoryStructureService.Type::type)
        .containsExactly("USER", "PERSON", "ORGANIZATION", "PROJECT", "PRODUCT", "PLACE");
  }

  @Test
  void removingATypeOrFieldLosesNoFact() {
    state("Anna Berg", "employer", "Acme", "current");
    state("Anna Berg", "phone", "123", "current");
    var types = records.types(crateId);
    var person = types.stream().filter(t -> t.type().equals("PERSON")).findFirst().orElseThrow();

    records.saveStructure(crateId, types.stream().map(t -> t.type().equals("PERSON")
        ? new MemoryStructureService.Type("PERSON", "Human", t.hint(),
            person.fields().stream().filter(f -> !f.field().equals("phone")).toList()) : t).toList());
    UUID anna = person("Anna");
    assertThat(records.card(crateId, anna).current()).extracting(MemoryFactService.Fact::field)
        .containsExactlyInAnyOrder("employer", null);

    records.saveStructure(crateId, records.types(crateId).stream().filter(t -> !t.type().equals("PERSON")).toList());
    assertThat(records.card(crateId, anna).record().type()).isEqualTo("OTHER");
    assertThat(records.card(crateId, anna).current()).extracting(MemoryFactService.Fact::field).containsOnlyNulls();
    assertThatThrownBy(() -> records.saveStructure(crateId, List.of())).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aConfirmedFactIsNeverReplacedWithoutAsking() {
    records.addFact(crateId, user, "employer", "Acme", "");

    var later = state("user", "employer", "Corvus", "current");

    assertThat(later.conflicts()).hasSize(1);
    assertThat(records.card(crateId, user).current()).extracting(MemoryFactService.Fact::status).containsOnly("disputed");
  }

  @Test
  void anEndedStatementAsksTooAndBothAnswersWork() {
    records.addFact(crateId, user, "employer", "Acme", "");
    var left = state("user", "employer", "Acme", "ended");
    assertThat(left.conflicts()).hasSize(1);
    var conflict = left.conflicts().getFirst();
    var mine = conflict.first().confirmed() ? conflict.first() : conflict.second();
    var marker = conflict.first().confirmed() ? conflict.second() : conflict.first();

    memory.resolveConflict(crateId, conflict.id(), marker.id(), false);

    assertThat(records.card(crateId, user).current()).isEmpty();
    assertThat(records.card(crateId, user).history()).extracting(MemoryFactService.Fact::id).containsExactly(mine.id());
  }

  @Test
  void correctEndConfirmAndDelete() {
    state("user", "residence", "Berlin", "current");
    var berlin = current(user);
    records.correct(crateId, berlin.id(), berlin.version(), "Bern", "");

    assertThat(records.card(crateId, user).history()).extracting(MemoryFactService.Fact::value, MemoryFactService.Fact::status)
        .containsExactly(tuple("Berlin", "corrected"));
    assertThat(memory.factsFor(crateId, berlin.sources(), null).notes().get(berlin.sources().getFirst()))
        .contains("was wrong").contains("Bern");
    assertThatThrownBy(() -> records.confirm(crateId, berlin.id(), berlin.version())).hasMessageContaining("changed");

    var bern = current(user);
    records.end(crateId, bern.id(), bern.version());
    assertThat(records.card(crateId, user).current()).isEmpty();
    var ended = records.card(crateId, user).history().stream().filter(f -> f.id().equals(bern.id())).findFirst().orElseThrow();
    records.deleteFact(crateId, ended.id(), ended.version());
    assertThat(records.card(crateId, user).history()).hasSize(1);
  }

  @Test
  void forgettingKeepsWhatWasTypedByHand() throws Exception {
    var stored = state("Anna Berg", "employer", "Acme", "current");
    UUID anna = person("Anna");
    var confirmed = current(anna);
    records.confirm(crateId, confirmed.id(), confirmed.version());
    records.addFact(crateId, anna, "", "", "Anna plays chess.");
    records.addAlias(crateId, anna, "Annie");

    memory.forget(crateId, stored.id());

    var card = records.card(crateId, anna);
    assertThat(card.current()).extracting(MemoryFactService.Fact::statement).containsExactly("Anna plays chess.");
    assertThat(card.aliases()).extracting(MemoryRecordService.Alias::alias).containsExactly("Annie");
  }

  @Test
  void recordsCanBeAddedRenamedRetypedAndRemoved() {
    UUID rex = records.create(crateId, "Rex", "Other");
    records.rename(crateId, rex, "Rexi");
    records.retype(crateId, rex, "Person");
    assertThat(records.card(crateId, rex).aliases()).extracting(MemoryRecordService.Alias::alias).containsExactly("Rex", "Rexi");
    assertThatThrownBy(() -> records.removeAlias(crateId, rex, "rexi")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> records.rename(crateId, user, "Bob")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> records.create(crateId, "Me", "USER")).isInstanceOf(IllegalArgumentException.class);
    records.delete(crateId, rex);
    assertThatThrownBy(() -> records.card(crateId, rex)).isInstanceOf(NoSuchElementException.class);
  }

  @Test
  void aViewerReadsButCannotEdit() {
    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
        new ApiKeyPrincipal("api-key:viewer", null, crateId, CrateMember.Role.VIEWER), "token",
        AuthorityUtils.createAuthorityList("ROLE_CRATE_KEY")));

    assertThat(records.card(crateId, user).record().type()).isEqualTo("USER");
    assertThatThrownBy(() -> records.addFact(crateId, user, "", "", "x")).isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> records.saveStructure(crateId, MemoryStructureService.DEFAULTS))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void namesAndAliasesAreFoundAsWholeWords() {
    UUID ann = records.create(crateId, "Ann", "Person");
    UUID annBerg = records.create(crateId, "Ann Berg", "Person");
    records.addAlias(crateId, annBerg, "Annie");

    assertThat(finder.find(crateId, "Is Annie in today?").named()).containsExactly(annBerg);
    assertThat(finder.find(crateId, "What does Ann Berg do?").named()).containsExactly(annBerg);
    assertThat(finder.find(crateId, "Ask Ann.").named()).containsExactly(ann);
    assertThat(finder.find(crateId, "An annual report").named()).isEmpty();
    assertThat(memory.factsFor(crateId, List.of(), "Ask Ann").block()).contains("Ann (person): no current facts")
        .contains("Other names on record").contains("Ann Berg");
  }

  @Test
  void withoutANameTheRecordThatStandsOutIsFound() throws Exception {
    UUID dog = records.create(crateId, "Rex", "Other");
    records.create(crateId, "Atlas", "Project");
    records.create(crateId, "Acme", "Organization");
    assertThat(finder.find(crateId, "How is my dog?").possible()).isEmpty(); // no embeddings

    when(embeddings.available()).thenReturn(true);
    when(embeddings.descriptor()).thenReturn(new EmbeddingProvider.ModelDescriptor("t", "m", "1", 2, true, "", ""));
    when(embeddings.embedDocuments(anyList())).thenAnswer(call -> call.<List<String>>getArgument(0).stream()
        .map(text -> text.startsWith("Rex") ? new float[] {1, 0} : new float[] {0.8f, 0.6f}).toList());
    when(embeddings.embedQuery(anyString())).thenReturn(new float[] {1, 0});
    finder.refresh(crateId);

    assertThat(finder.find(crateId, "How is my dog?").possible()).containsExactly(dog);
  }
}
