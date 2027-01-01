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
  @Autowired tech.wenisch.contextcrate.memory.MemorySettingsService waiting;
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
    waiting.updateWaitForStore(crate.getId(), true);

    assertThat(repository.findById(crate.getId()).orElseThrow().getKind()).isEqualTo(Crate.Kind.MEMORY);
    Map<String, Object> rag = jdbc.queryForMap(
        "select retrieval_mode, image_indexing_enabled, graph_extraction_enabled from crate_rag_settings where crate_id = ?",
        crate.getId());
    assertThat(rag).containsEntry("retrieval_mode", "hybrid").containsEntry("image_indexing_enabled", false)
        .containsEntry("graph_extraction_enabled", false);
    assertThat(jdbc.queryForMap("select strategy, facts_enabled, relations_enabled, hop_depth from crate_memory_settings where crate_id = ?",
        crate.getId())).containsEntry("strategy", "raw").containsEntry("facts_enabled", true)
        .containsEntry("relations_enabled", true).containsEntry("hop_depth", 2);
    assertThat(crates.create("Documents", null).getKind()).isEqualTo(Crate.Kind.DOCUMENT);
  }

  @Test
  void withoutAnAnswerModelAMemoryCrateStaysOnStandardRetrieval() {
    Crate crate = crates.create("Memory", null, null, Crate.Kind.MEMORY);
    waiting.updateWaitForStore(crate.getId(), true);

    assertThat(jdbc.queryForObject("select retrieval_strategy from crate_rag_settings where crate_id = ?", String.class,
        crate.getId())).isEqualTo("standard");
  }

  @Autowired MemoryService memory;
  @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
  tech.wenisch.contextcrate.answer.RagSettingsService ragSettings;

  @Test
  void withBothProvidersANewMemoryCrateUsesPropositions() {
    org.mockito.Mockito.doNothing().when(ragSettings).validateProviders(org.mockito.ArgumentMatchers.any());

    Crate crate = crates.create("Memory", null, null, Crate.Kind.MEMORY);
    waiting.updateWaitForStore(crate.getId(), true);

    assertThat(jdbc.queryForMap(
        "select retrieval_strategy, proposition_failure_policy from crate_rag_settings where crate_id = ?", crate.getId()))
        .containsEntry("retrieval_strategy", "proposition").containsEntry("proposition_failure_policy", "embed-source-chunk");
  }

  @Test
  void backupKeepsTheKnownNames() throws Exception {
    Crate crate = crates.create("Memory", null, null, Crate.Kind.MEMORY);
    waiting.updateWaitForStore(crate.getId(), true);
    memory.store(crate.getId(), new MemoryService.StoreRequest("Anna Müller runs billing", null, null, null, null, null,
        java.util.List.of(new EntityResolutionService.EntityInput("Anna Müller", "PERSON", null))));
    memory.store(crate.getId(), new MemoryService.StoreRequest("Anna called", null, null, null, null, null,
        java.util.List.of(new EntityResolutionService.EntityInput("Anna", "PERSON", null))));

    var bundle = Files.createTempFile("memory-names", ".zip");
    try {
      portable.exportTo(crate.getId(), bundle, false);
      UUID imported = portable.importFrom(bundle).crateId();
      assertThat(memory.entities(imported)).extracting(EntityResolutionService.Entity::name).containsExactly("Anna Müller");
      assertThat(memory.pendingEntities(imported)).singleElement()
          .satisfies(p -> assertThat(p.candidates()).hasSize(1));
    } finally {
      Files.deleteIfExists(bundle);
    }
  }

  @Test
  void backupKeepsFactsAndOpenConflicts() throws Exception {
    Crate crate = crates.create("Memory", null, null, Crate.Kind.MEMORY);
    waiting.updateWaitForStore(crate.getId(), true);
    for (String diet : java.util.List.of("vegetarian", "eats meat"))
      memory.store(crate.getId(), new MemoryService.StoreRequest("diet " + diet, null, null, null, null, null,
          java.util.List.of(), java.util.List.of(new MemoryExtractionService.FactInput("user", "diet", diet, "", "current"))));

    var bundle = Files.createTempFile("memory-facts", ".zip");
    try {
      portable.exportTo(crate.getId(), bundle, false);
      UUID imported = portable.importFrom(bundle).crateId();
      assertThat(memory.factsAbout(imported, "user")).extracting(MemoryFactService.Fact::status)
          .containsExactly("disputed", "disputed");
      assertThat(memory.openConflicts(imported)).singleElement()
          .satisfies(c -> assertThat(c.first().sources()).hasSize(1));
    } finally {
      Files.deleteIfExists(bundle);
    }
  }

  @Autowired MemoryRecordService records;

  @Test
  void backupKeepsTheStructureAndHandEdits() throws Exception {
    Crate crate = crates.create("Memory", null, null, Crate.Kind.MEMORY);
    waiting.updateWaitForStore(crate.getId(), true);
    records.saveStructure(crate.getId(), java.util.List.of(new MemoryStructureService.Type("USER", "Me", "me",
        java.util.List.of(new MemoryStructureService.Field("shoe_size", "Shoe size", "flag")))));
    UUID user = records.records(crate.getId(), "", "USER", "name").getFirst().id();
    records.addFact(crate.getId(), user, "shoe_size", "42", "");

    var bundle = Files.createTempFile("memory-structure", ".zip");
    try {
      portable.exportTo(crate.getId(), bundle, false);
      UUID imported = portable.importFrom(bundle).crateId();
      assertThat(records.types(imported)).extracting(MemoryStructureService.Type::label).containsExactly("Me");
      assertThat(memory.factsAbout(imported, "user")).singleElement()
          .satisfies(f -> assertThat(f.confirmed() && f.manual()).isTrue());
    } finally {
      Files.deleteIfExists(bundle);
    }
  }

  @Test
  void refusesDocumentSources() {
    Crate crate = crates.create("Memory", null, null, Crate.Kind.MEMORY);
    waiting.updateWaitForStore(crate.getId(), true);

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
    waiting.updateWaitForStore(crate.getId(), true);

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
