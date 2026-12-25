package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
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
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.service.CrateService;

/** Entity resolution through the real store path, with a fake answer model. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:memory-entity-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/it-data-memory-entity/artifacts",
      "contextcrate.index.path=target/it-data-memory-entity/index",
      "contextcrate.embeddings.enabled=false"
    })
@ActiveProfiles("test")
class EntityResolutionServiceTest {
  @Autowired MemoryService memory;
  @Autowired CrateService crates;
  @Autowired RagSettingsService settings;
  @Autowired JdbcTemplate jdbc;
  @MockitoBean AnswerGenerationProvider llm;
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

  private void model(String reply) throws Exception {
    when(llm.available()).thenReturn(true);
    when(llm.complete(anyList(), anyDouble())).thenReturn(reply);
  }

  private static String verdict(String value) {
    return "{\"verdicts\":[{\"candidate\":1,\"verdict\":\"" + value + "\"}]}";
  }

  private MemoryService.StoreResult store(String content, String name) {
    return memory.store(crateId, new MemoryService.StoreRequest(content, null, null, null, null, null,
        List.of(new EntityResolutionService.EntityInput(name, "person", null))));
  }

  @Test
  void normalizedNamesAndTitlesMeanTheSameEntity() {
    var first = store("Anna Müller runs billing", "Anna Müller").entities().getFirst();
    var second = store("Dr. ANNA MULLER is on leave", "Dr. ANNA MULLER").entities().getFirst();

    assertThat(first.status()).isEqualTo("created");
    assertThat(second.status()).isEqualTo("linked");
    assertThat(second.entityId()).isEqualTo(first.entityId());
    assertThat(memory.entities(crateId)).hasSize(1);
  }

  @Test
  void writingTheSameThingTwiceChangesNothing() {
    var first = store("Anna Müller runs billing", "Anna Müller");
    var second = store("Anna Müller runs billing", "Anna Müller");

    assertThat(second.id()).isEqualTo(first.id());
    assertThat(second.entities()).extracting(EntityResolutionService.Resolved::mentionId)
        .containsExactly(first.entities().getFirst().mentionId());
    assertThat(memory.list(crateId, 10, 0, true).total()).isEqualTo(1);
    assertThat(memory.entities(crateId)).singleElement().satisfies(e -> assertThat(e.mentions()).isEqualTo(1));
  }

  @Test
  void aSimilarNameStaysPendingUntilTheUserAnswers() {
    var anna = store("Anna Müller runs billing", "Anna Müller").entities().getFirst();
    var pending = store("Anna wants a report", "Anna").entities().getFirst();
    var again = store("Anna called", "Anna").entities().getFirst();

    assertThat(pending.status()).isEqualTo("pending");
    assertThat(pending.candidates()).extracting(EntityResolutionService.Candidate::id).containsExactly(anna.entityId());

    var answered = memory.resolveEntity(crateId, pending.mentionId(), anna.entityId(), false);
    assertThat(answered.entityId()).isEqualTo(anna.entityId());
    assertThat(memory.resolveEntity(crateId, pending.mentionId(), anna.entityId(), false).entityId()).isEqualTo(anna.entityId());
    assertThat(memory.entitiesOf(crateId, again.entryId()).getFirst().entityId()).isEqualTo(anna.entityId());
    assertThat(memory.pendingEntities(crateId)).isEmpty();
    // The answer is remembered as an alias.
    assertThat(store("Anna is back", "Anna").entities().getFirst().entityId()).isEqualTo(anna.entityId());
    // Answering again, even differently with "new", changes nothing.
    assertThat(memory.resolveEntity(crateId, pending.mentionId(), null, true).entityId()).isEqualTo(anna.entityId());
    assertThat(memory.entities(crateId)).hasSize(1);
    assertThatThrownBy(() -> memory.resolveEntity(crateId, pending.mentionId(), UUID.randomUUID(), false))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theUserCanSayItIsSomeoneNew() {
    var anna = store("Anna Müller runs billing", "Anna Müller").entities().getFirst();
    var pending = store("Anna wants a report", "Anna").entities().getFirst();

    var answered = memory.resolveEntity(crateId, pending.mentionId(), null, true);

    assertThat(answered.entityId()).isNotEqualTo(anna.entityId());
    assertThat(memory.entities(crateId)).hasSize(2);
  }

  @Test
  void theModelDecidesFromTheContext() throws Exception {
    var anna = store("Anna Müller runs billing", "Anna Müller").entities().getFirst();

    model(verdict("same"));
    assertThat(store("Anna closed the invoices", "Anna").entities().getFirst().entityId()).isEqualTo(anna.entityId());
    model(verdict("different"));
    assertThat(store("Ana is a nurse in Porto", "Ana Muller").entities().getFirst().status()).isEqualTo("created");
    model("{\"verdicts\":[]}");
    assertThat(store("Müller phoned", "Müller").entities().getFirst().status()).isEqualTo("pending");
  }

  @Test
  void theServerExtractsNamesWhenTheAgentSendsNone() throws Exception {
    model("```json\n{\"entities\":[{\"name\":\"Projekt Atlas\",\"type\":\"project\",\"context\":\"a migration\"}]}\n```");

    var stored = memory.store(crateId, new MemoryService.StoreRequest("Projekt Atlas starts in May"));
    var repeated = memory.store(crateId, new MemoryService.StoreRequest("Projekt Atlas starts in May"));

    assertThat(stored.entities()).extracting(EntityResolutionService.Resolved::name).containsExactly("Projekt Atlas");
    assertThat(repeated.entities()).hasSize(1);
    org.mockito.Mockito.verify(llm, org.mockito.Mockito.times(1)).complete(anyList(), anyDouble());
  }

  @Test
  void aBrokenModelNeverFailsTheStoreAndTheNextCallRetries() throws Exception {
    model("no json");
    var stored = memory.store(crateId, new MemoryService.StoreRequest("Bob owns the deploy"));
    assertThat(stored.entities()).isEmpty();

    model("{\"entities\":[{\"name\":\"Bob\",\"type\":\"PERSON\",\"context\":\"owns the deploy\"}]}");
    assertThat(memory.store(crateId, new MemoryService.StoreRequest("Bob owns the deploy")).entities()).hasSize(1);
  }

  @Test
  void theSettingSwitchesSourcesOff() {
    settings.updateMemoryEntitySource(crateId, "off");
    assertThat(store("Anna Müller runs billing", "Anna Müller").entities()).isEmpty();
    assertThatThrownBy(() -> settings.updateMemoryEntitySource(crateId, "nonsense"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void forgettingAnEntryForgetsItsNames() throws Exception {
    var stored = store("Anna Müller runs billing", "Anna Müller");

    memory.forget(crateId, stored.id());

    assertThat(memory.entities(crateId)).isEmpty();
    assertThat(jdbc.queryForObject("select count(*) from memory_entity_alias where crate_id = ?", Long.class, crateId)).isZero();
  }

  @Test
  void parallelWritesOfOneNameGiveOneEntity() throws Exception {
    SecurityContext context = SecurityContextHolder.getContext();
    try (var pool = Executors.newFixedThreadPool(4)) {
      var tasks = IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> {
        SecurityContextHolder.setContext(context);
        return store("Carla Weber note " + i, "Carla Weber");
      })).toList();
      for (var task : tasks) task.get();
    }

    assertThat(memory.entities(crateId)).singleElement().satisfies(e -> assertThat(e.mentions()).isEqualTo(8));
  }
}
