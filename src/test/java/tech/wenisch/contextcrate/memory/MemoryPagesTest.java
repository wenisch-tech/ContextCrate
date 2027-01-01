package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.service.CrateService;

/** The memory pages and the memory settings render and save. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:memory-pages-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/it-data-memory-pages/artifacts",
      "contextcrate.index.path=target/it-data-memory-pages/index",
      "contextcrate.embeddings.enabled=false"
    })
@ActiveProfiles("test")
class MemoryPagesTest {
  @Autowired tech.wenisch.contextcrate.memory.MemorySettingsService waiting;
  @Autowired org.springframework.web.context.WebApplicationContext context;
  MockMvc mvc;
  @Autowired MemoryService memory;
  @Autowired MemoryRecordService records;
  @Autowired CrateService crates;
  @Autowired JdbcTemplate jdbc;

  @Test
  void theMemoryPagesAndSettingsRenderAndSave() throws Exception {
    mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(context)
        .apply(org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity()).build();
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    var auth = new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    UUID crateId = crates.create("Memory", null, null, Crate.Kind.MEMORY).getId();
    waiting.updateWaitForStore(crateId, true);
    var saved = mvc.perform(post("/crates/" + crateId + "/settings/memory").with(authentication(auth)).with(csrf())
        .param("memoryMode", "full").param("memoryLastK", "4").param("sessionsEnabled", "true").param("summaryEnabled", "true")
        .param("summaryTriggerMessages", "5")).andReturn().getResponse();
    assertThat(saved.getRedirectedUrl()).contains("memorySaved");
    SecurityContextHolder.getContext().setAuthentication(auth);
    memory.store(crateId, new MemoryService.StoreRequest("hello", null, "user", List.of(), null, null));

    for (String path : List.of("/settings", "/memory")) {
      var response = mvc.perform(get("/crates/" + crateId + path).with(authentication(auth))).andReturn().getResponse();
      assertThat(response.getStatus()).as(path + ": " + response.getContentAsString()).isEqualTo(200);
      if (path.equals("/memory")) assertThat(response.getContentAsString()).contains("sess-");
    }
    String session = jdbc.queryForObject("select memory_session_id from normalized_document where crate_id = ?", String.class, crateId);
    var page = mvc.perform(get("/crates/" + crateId + "/memory/session").param("id", session).with(authentication(auth))).andReturn().getResponse();
    assertThat(page.getStatus()).as(page.getContentAsString()).isEqualTo(200);
    assertThat(page.getContentAsString()).contains("hello");
    var settings = mvc.perform(get("/crates/" + crateId + "/settings").with(authentication(auth))).andReturn().getResponse().getContentAsString();
    assertThat(settings).contains("memory-summary-trigger").contains("name=\"sessionsEnabled\"");
  }

  @Test
  void openNameQuestionsAreShownAndCanBeAnswered() throws Exception {
    mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(context)
        .apply(org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity()).build();
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    var auth = new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    UUID crateId = crates.create("Names", null, null, Crate.Kind.MEMORY).getId();
    waiting.updateWaitForStore(crateId, true);
    for (String name : List.of("Anna Müller", "Anna"))
      memory.store(crateId, new MemoryService.StoreRequest(name + " called", null, null, null, null, null,
          List.of(new EntityResolutionService.EntityInput(name, "PERSON", null))));
    var mention = memory.pendingEntities(crateId).getFirst();

    var page = mvc.perform(get("/crates/" + crateId + "/memory").with(authentication(auth))).andReturn().getResponse();
    assertThat(page.getStatus()).as(page.getContentAsString()).isEqualTo(200);
    assertThat(page.getContentAsString()).contains("Open name questions").contains("Same as Anna Müller").contains("Anna Müller");

    SecurityContextHolder.getContext().setAuthentication(auth);
    mvc.perform(post("/crates/" + crateId + "/memory/entities/" + mention.mentionId()).with(authentication(auth)).with(csrf())
        .param("entityId", mention.candidates().getFirst().id().toString()));
    SecurityContextHolder.getContext().setAuthentication(auth);
    assertThat(memory.pendingEntities(crateId)).isEmpty();
  }

  @Test
  void factsAndConflictsAreShownAndFieldsAreSaved() throws Exception {
    mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(context)
        .apply(org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity()).build();
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    var auth = new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    UUID crateId = crates.create("Facts", null, null, Crate.Kind.MEMORY).getId();
    waiting.updateWaitForStore(crateId, true);
    for (String diet : List.of("vegetarian", "eats meat"))
      memory.store(crateId, new MemoryService.StoreRequest("diet " + diet, null, null, null, null, null, List.of(),
          List.of(new MemoryExtractionService.FactInput("user", "diet", diet, "", "current"))));
    var conflict = memory.openConflicts(crateId).getFirst();

    var page = mvc.perform(get("/crates/" + crateId + "/memory").with(authentication(auth))).andReturn().getResponse();
    assertThat(page.getStatus()).as(page.getContentAsString()).isEqualTo(200);
    assertThat(page.getContentAsString()).contains("Conflicting facts").contains("eats meat");

    SecurityContextHolder.getContext().setAuthentication(auth);
    mvc.perform(post("/crates/" + crateId + "/memory/conflicts/" + conflict.id()).with(authentication(auth)).with(csrf())
        .param("bothTrue", "true"));
    mvc.perform(post("/crates/" + crateId + "/memory/structure").with(authentication(auth)).with(csrf())
        .param("structure", "[{\"type\":\"USER\",\"label\":\"User\",\"fields\":[{\"field\":\"\",\"label\":\"Pets, plural\",\"policy\":\"keep\"}]}]"));
    var structure = mvc.perform(get("/crates/" + crateId + "/memory").param("tab", "structure").with(authentication(auth)))
        .andReturn().getResponse();
    assertThat(structure.getStatus()).as(structure.getContentAsString()).isEqualTo(200);
    assertThat(structure.getContentAsString()).contains("Pets, plural").contains("memoryStructure");
    var settings = mvc.perform(get("/crates/" + crateId + "/settings").with(authentication(auth))).andReturn().getResponse();
    assertThat(settings.getStatus()).as(settings.getContentAsString()).isEqualTo(200);
    assertThat(settings.getContentAsString()).contains("memoryFactsEnabled");
    SecurityContextHolder.getContext().setAuthentication(auth);
    assertThat(memory.openConflicts(crateId)).isEmpty();

    // The record card: add, correct and confirm through the forms.
    UUID user = records.records(crateId, "", "USER", "name").getFirst().id();
    String card = "/crates/" + crateId + "/memory/records/" + user;
    mvc.perform(post(card + "/add-fact").with(authentication(auth)).with(csrf()).param("statement", "Has a dog called Rex."));
    var shown = mvc.perform(get(card).with(authentication(auth))).andReturn().getResponse();
    assertThat(shown.getStatus()).as(shown.getContentAsString()).isEqualTo(200);
    assertThat(shown.getContentAsString()).contains("Has a dog called Rex.").contains("entered by hand").contains("No longer true");
    var refused = mvc.perform(post(card + "/rename").with(authentication(auth)).with(csrf()).param("name", "Bob"))
        .andReturn().getResponse();
    assertThat(refused.getRedirectedUrl()).contains("error=");
  }

  @Test
  void theTokenWindowShowsHowFullEachSessionIs() throws Exception {
    mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(context)
        .apply(org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity()).build();
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    var auth = new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    UUID crateId = crates.create("Window", null, null, Crate.Kind.MEMORY).getId();
    waiting.updateWaitForStore(crateId, true);
    mvc.perform(post("/crates/" + crateId + "/settings/memory").with(authentication(auth)).with(csrf())
        .param("memoryMode", "token-budget").param("memoryTokenBudget", "100").param("memoryTokenizer", "cl100k_base")
        .param("sessionsEnabled", "true"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    String id = memory.store(crateId, new MemoryService.StoreRequest("first " + "word ".repeat(60), null, "user", List.of(), null, null)).sessionId();
    memory.store(crateId, new MemoryService.StoreRequest("second " + "word ".repeat(60), id, "assistant", List.of(), null, null));

    var overview = mvc.perform(get("/crates/" + crateId + "/memory").with(authentication(auth))).andReturn().getResponse();
    assertThat(overview.getStatus()).isEqualTo(200);
    assertThat(overview.getContentAsString()).contains("ov-gauge").contains("tokens").contains("older not recalled");
    var page = mvc.perform(get("/crates/" + crateId + "/memory/session").param("id", id).with(authentication(auth))).andReturn().getResponse();
    assertThat(page.getStatus()).as(page.getContentAsString()).isEqualTo(200);
    assertThat(page.getContentAsString()).contains("Token window").contains("is-dropped").contains("cl100k_base");
  }

  @Test
  void aMemoryCrateShowsNoRagSettingsOrPagesAndARagCrateKeepsThem() throws Exception {
    mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(context)
        .apply(org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity()).build();
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    var auth = new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    UUID memoryCrate = crates.create("Settings", null, null, Crate.Kind.MEMORY).getId();
    waiting.updateWaitForStore(memoryCrate, true);
    UUID ragCrate = crates.create("Documents", null).getId();

    var settings = page(auth, "/crates/" + memoryCrate + "/settings").getContentAsString();
    assertThat(settings).contains("id=\"memory\"", "id=\"memory-connections\"", "memoryHopDepth", "id=\"memory-search\"",
        "id=\"embeddings\"", "id=\"answer-model\"");
    assertThat(settings).doesNotContain("id=\"retrieval\"", "id=\"graph-rag\"", "id=\"hyde\"", "id=\"grounding\"",
        "id=\"system-prompt\"", "href=\"/crates/" + memoryCrate + "/chat\"", "/crates/" + memoryCrate + "/sources\"");

    var rag = page(auth, "/crates/" + ragCrate + "/settings").getContentAsString();
    assertThat(rag).contains("id=\"retrieval\"", "id=\"graph-rag\"", "href=\"/crates/" + ragCrate + "/chat\"",
        "href=\"/crates/" + ragCrate + "/knowledge-graph\"");
    assertThat(rag).doesNotContain("memoryHopDepth", "id=\"memory-connections\"");

    var dashboard = page(auth, "/crates/" + memoryCrate).getContentAsString();
    assertThat(dashboard).contains("Memory setup").doesNotContain("Ask this crate", "Recent ingestion runs");

    for (String hidden : List.of("/chat", "/sources", "/sources/new", "/extractions", "/evaluation"))
      assertThat(page(auth, "/crates/" + memoryCrate + hidden).getRedirectedUrl()).as(hidden)
          .isEqualTo("/crates/" + memoryCrate + "/memory");
    assertThat(page(auth, "/crates/" + memoryCrate + "/knowledge-graph").getRedirectedUrl())
        .isEqualTo("/crates/" + memoryCrate + "/memory/graph");
    assertThat(page(auth, "/crates/" + ragCrate + "/chat").getStatus()).isEqualTo(200);

    // Saving the memory settings changes the shared retrieval settings it shows and nothing else.
    jdbc.update("update crate_rag_settings set strict_grounding = true where crate_id = ?", memoryCrate);
    SecurityContextHolder.getContext().setAuthentication(auth);
    mvc.perform(post("/crates/" + memoryCrate + "/settings/memory").with(authentication(auth)).with(csrf())
        .param("memoryMode", "smart").param("retrievalMode", "fusion").param("fusionVectorWeight", "0.8")
        .param("memoryRelationsEnabled", "true").param("memoryHopDepth", "3").param("memoryMaxPaths", "7"));
    assertThat(jdbc.queryForMap("select retrieval_mode, strict_grounding from crate_rag_settings where crate_id = ?", memoryCrate))
        .containsEntry("retrieval_mode", "fusion").containsEntry("strict_grounding", true);
    assertThat(jdbc.queryForMap("select hop_depth, max_paths, relations_enabled from crate_memory_settings where crate_id = ?",
        memoryCrate)).containsEntry("hop_depth", 3).containsEntry("max_paths", 7).containsEntry("relations_enabled", true);
  }

  @Test
  void theFullAddressAndHowToConnectAreShown() throws Exception {
    mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(context)
        .apply(org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity()).build();
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    var auth = new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    UUID crateId = crates.create("Connect", null, null, Crate.Kind.MEMORY).getId();
    String address = "https://app.example.com/api/v1/crates/" + crateId + "/memory/mcp";

    var dashboard = page(auth, "https://app.example.com:443/crates/" + crateId).getContentAsString();
    assertThat(dashboard).contains(address, "data-origin=\"https://app.example.com\"",
        "href=\"/crates/" + crateId + "/memory/connect\"");
    var connect = page(auth, "https://app.example.com:443/crates/" + crateId + "/memory/connect");
    assertThat(connect.getStatus()).as(connect.getContentAsString()).isEqualTo(200);
    assertThat(connect.getContentAsString()).contains(address, "claude mcp add", "config.toml", "mcp_config.json", "Open WebUI", ".hermes/config.yaml",
        "This is your long-term memory", "/crates/" + crateId + "/api-keys");
  }

  @Test
  void connectionsAreShownConnectedAskedAboutAndMerged() throws Exception {
    mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(context)
        .apply(org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity()).build();
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    var auth = new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    UUID crateId = crates.create("Connections", null, null, Crate.Kind.MEMORY).getId();
    waiting.updateWaitForStore(crateId, true);
    for (var said : List.of(List.of("Anna", "works on", "Falcon"), List.of("Bob", "works", "Heron")))
      memory.store(crateId, new MemoryService.StoreRequest(String.join(" ", said), null, null, null, null, null,
          List.of(new EntityResolutionService.EntityInput(said.get(0), "PERSON", null)),
          List.of(new MemoryExtractionService.FactInput(said.get(0), "", "", "", "", said.get(1), said.get(2)))));
    UUID anna = records.records(crateId, "Anna", null, "name").getFirst().id();
    UUID falcon = records.records(crateId, "Falcon", null, "name").getFirst().id();
    UUID heron = records.records(crateId, "Heron", null, "name").getFirst().id();

    assertThat(page(auth, "/crates/" + crateId + "/memory/graph").getContentAsString())
        .contains("Memory graph", "data-graph-url=\"/api/v1/crates/" + crateId + "/memory/graph\"");
    assertThat(page(auth, "/api/v1/crates/" + crateId + "/memory/graph").getContentAsString())
        .contains("\"name\":\"Anna\"", "\"source\"", "\"communities\":[]");
    assertThat(page(auth, "/api/v1/crates/" + crateId + "/memory/graph/entities/" + falcon).getContentAsString())
        .contains("\"relation\":\"works on\"", "\"incoming\":true", "/memory/records/" + falcon);

    var card = "/crates/" + crateId + "/memory/records/";
    assertThat(page(auth, card + anna).getContentAsString()).contains("works on:", card + falcon, "Add relation");
    assertThat(page(auth, card + falcon).getContentAsString()).contains("Connected from", "works on → Falcon");
    mvc.perform(post(card + anna + "/connect").with(authentication(auth)).with(csrf())
        .param("predicate", "knows").param("objectId", heron.toString()));
    SecurityContextHolder.getContext().setAuthentication(auth);
    assertThat(records.card(crateId, heron).incoming()).extracting(MemoryFactService.Fact::predicate)
        .containsExactlyInAnyOrder("works", "knows");

    var memoryPage = page(auth, "/crates/" + crateId + "/memory").getContentAsString();
    assertThat(memoryPage).contains("Relations that may mean the same", "Opposite direction", "Merge into", "works on");
    var question = records.predicates(crateId).questions().getFirst();
    mvc.perform(post("/crates/" + crateId + "/memory/predicate-questions/" + question.id()).with(authentication(auth))
        .with(csrf()).param("answer", "same"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    assertThat(records.predicates(crateId).questions()).isEmpty();
    assertThat(page(auth, "/crates/" + crateId + "/memory").getContentAsString()).contains("Remove wording works");
    mvc.perform(post("/crates/" + crateId + "/memory/predicates/remove-alias").with(authentication(auth)).with(csrf())
        .param("alias", "works"));
    mvc.perform(post("/crates/" + crateId + "/memory/predicates/merge").with(authentication(auth)).with(csrf())
        .param("predicate", "knows").param("into", "works_on"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    assertThat(page(auth, "/api/v1/crates/" + crateId + "/memory/predicates").getContentAsString())
        .contains("\"alias\":\"knows\"").doesNotContain("\"alias\":\"works\"");

    UUID ragCrate = crates.create("Documents", null).getId();
    assertThat(page(auth, "/crates/" + ragCrate + "/memory/graph").getStatus()).isNotEqualTo(200);
  }

  private org.springframework.mock.web.MockHttpServletResponse page(UsernamePasswordAuthenticationToken auth, String path)
      throws Exception {
    var response = mvc.perform(get(path).with(authentication(auth))).andReturn().getResponse();
    SecurityContextHolder.getContext().setAuthentication(auth);
    return response;
  }
}
