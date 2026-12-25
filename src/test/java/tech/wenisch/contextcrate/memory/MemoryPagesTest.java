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
}
