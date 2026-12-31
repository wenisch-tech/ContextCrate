package tech.wenisch.contextcrate.role;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.service.ApiKeyService;
import tech.wenisch.contextcrate.storage.ArtifactStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Roles from the outside: every limit through the interfaces people and agents use, on the real schema. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.url=jdbc:h2:mem:access-roles;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
    "contextcrate.embeddings.enabled=false",
    "contextcrate.artifacts.path=target/access-roles-data/artifacts",
    "contextcrate.index.path=target/access-roles-data/index"})
@ActiveProfiles("standalone")
class AccessRolesIntegrationTest {
  private static final String ADMIN = "admin@contextcrate.local", PASSWORD = "a-long-password";
  @LocalServerPort int port;
  @Autowired AppUserRepository users;
  @Autowired CrateRepository crates;
  @Autowired CrateMemberRepository members;
  @Autowired PasswordEncoder passwords;
  @Autowired RoleStore store;
  @Autowired RoleService roles;
  @Autowired PermissionService permissions;
  @Autowired ApiKeyService apiKeys;
  @Autowired ArtifactStore artifacts;
  @Autowired JdbcTemplate jdbc;
  private final JsonMapper mapper = JsonMapper.builder().build();
  private AppUser user;

  @BeforeEach
  void user() { user = newUser(); }

  private AppUser newUser() {
    return users.saveAndFlush(new AppUser(UUID.randomUUID(), UUID.randomUUID() + "@example.test", passwords.encode(PASSWORD), "USER", false));
  }

  /** A role that allows everything except the given, held by {@link #user}. */
  private AccessRole hold(Map<Limit, Long> limits, Permission... without) {
    var allowed = EnumSet.allOf(Permission.class);
    allowed.removeAll(List.of(without));
    var role = TestPermissions.role("Role " + UUID.randomUUID(), allowed, limits);
    store.insert(role);
    store.assign(user.getId(), RoleStore.Origin.MANUAL, List.of(role.id()));
    return role;
  }

  private final HttpClient plain = HttpClient.newHttpClient();

  private HttpResponse<String> call(String method, String path, String authorization, Object body) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Authorization", authorization)
        .header("Accept", path.startsWith("/api") ? "application/json" : path.startsWith("/mcp") ? "application/json, text/event-stream" : "text/html").header("Content-Type", "application/json")
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
    return plain.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static String basic(String email, String password) {
    return "Basic " + Base64.getEncoder().encodeToString((email + ":" + password).getBytes(StandardCharsets.UTF_8));
  }

  private String mine() { return basic(user.getEmail(), PASSWORD); }
  private static String admin() { return basic(ADMIN, "admin"); }
  private JsonNode json(HttpResponse<String> response) { return mapper.readTree(response.body()); }

  private UUID crate() throws Exception {
    var created = call("POST", "/api/v1/crates", mine(), Map.of("name", "Mine"));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    return UUID.fromString(json(created).get("id").asText());
  }

  @Test
  void oneCrateAndNobodyElseInIt() throws Exception {
    hold(Map.of(Limit.CRATES, 1L), Permission.ADD_MEMBERS);
    UUID crate = crate();

    var second = call("POST", "/api/v1/crates", mine(), Map.of("name", "Second"));
    assertThat(second.statusCode()).isEqualTo(403);
    assertThat(second.body()).contains("limit of 1 crate");
    assertThat(call("GET", "/crates/new", mine(), null).statusCode()).isEqualTo(302);

    var member = call("PUT", "/api/v1/crates/" + crate + "/members", mine(), Map.of("email", ADMIN, "role", "VIEWER"));
    assertThat(member.statusCode()).isEqualTo(403);
    assertThat(call("GET", "/crates/" + crate + "/permissions", mine(), null).body())
        .contains("Members cannot be added to this crate").doesNotContain("id=\"member-email\"");

    // It binds every owner of the crate, not only the user it belongs to.
    var owner = newUser();
    members.saveAndFlush(new CrateMember(crate, owner.getId(), CrateMember.Role.OWNER, owner.getId()));
    assertThat(call("PUT", "/api/v1/crates/" + crate + "/members", basic(owner.getEmail(), PASSWORD), Map.of("email", ADMIN, "role", "VIEWER")).statusCode()).isEqualTo(403);
    // Someone who is a member already can still be changed.
    assertThat(call("PUT", "/api/v1/crates/" + crate + "/members", mine(), Map.of("email", owner.getEmail(), "role", "VIEWER")).statusCode()).isEqualTo(200);
  }

  @Test
  void additionalMembersAreCountedWithoutTheResponsibleUser() throws Exception {
    hold(Map.of(Limit.MEMBERS, 1L));
    UUID crate = crate();
    assertThat(call("PUT", "/api/v1/crates/" + crate + "/members", mine(), Map.of("email", newUser().getEmail(), "role", "VIEWER")).statusCode()).isEqualTo(200);
    var refused = call("PUT", "/api/v1/crates/" + crate + "/members", mine(), Map.of("email", newUser().getEmail(), "role", "VIEWER"));
    assertThat(refused.statusCode()).isEqualTo(409);
    assertThat(refused.body()).contains("limit of 1");
  }

  @Test
  void twoRequestsAtOnceCannotBothTakeTheLastCrate() throws Exception {
    hold(Map.of(Limit.CRATES, 1L));
    var start = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(6)) {
      var results = new ArrayList<Future<Integer>>();
      for (int i = 0; i < 6; i++) results.add(executor.submit(() -> {
        start.await();
        return call("POST", "/api/v1/crates", mine(), Map.of("name", "Race")).statusCode();
      }));
      start.countDown();
      var codes = new ArrayList<Integer>();
      for (var result : results) codes.add(result.get(30, TimeUnit.SECONDS));
      assertThat(codes).filteredOn(c -> c == 201).hasSize(1);
      assertThat(codes).filteredOn(c -> c != 201).allMatch(c -> c == 403 || c == 409);
    }
    assertThat(permissions.crates(user.getId())).isEqualTo(1);
  }

  @Test
  void crateTypesAndStoresFollowTheRole() throws Exception {
    hold(Map.of(), Permission.MEMORY_CRATES, Permission.BUILT_IN_SEARCH);
    assertThat(call("POST", "/api/v1/crates", mine(), Map.of("name", "M", "kind", "MEMORY")).statusCode()).isEqualTo(403);
    var refused = call("POST", "/api/v1/crates", mine(), Map.of("name", "D"));
    assertThat(refused.statusCode()).isEqualTo(422);
    assertThat(refused.body()).contains("search backend of your own");
    assertThat(call("GET", "/crates/new", mine(), null).body()).contains("builtInSearch: false", "Your role does not allow this type");
  }

  @Test
  void sourcesAreLimitedByNumberTypeAndSchedule() throws Exception {
    var role = hold(Map.of(Limit.SOURCES, 1L, Limit.SCHEDULE_MINUTES, 60L));
    UUID crate = crate();
    store.write(new AccessRole(role.id(), role.name(), null, false, role.permissions(), role.limits(), role.modelAccess(), Set.of(), false, Set.of(ConnectorType.HTTPS), Map.of(), List.of()));

    assertThatThrownBy(() -> as(() -> sources.create(crate, "Git", null, ConnectorType.GIT, SourceConfiguration.git("https://example.com/r.git"))))
        .hasMessageContaining("does not allow sources of the type GIT");
    var source = sources.create(crate, "Web", null, ConnectorType.HTTPS, SourceConfiguration.https("https://example.com/"));
    assertThatThrownBy(() -> sources.create(crate, "Web 2", null, ConnectorType.HTTPS, SourceConfiguration.https("https://example.com/")))
        .isInstanceOf(LimitExceededException.class).hasMessageContaining("limit of 1");

    var config = IngestionConfiguration.web(new CrawlConfiguration(
        new CrawlConfiguration.Scope("https://example.com/", Set.of("example.com"), List.of(), List.of(), 1, 1, false, false),
        new CrawlConfiguration.Politeness("Test", "", true, 1, 0, 5000),
        new CrawlConfiguration.Reliability(1, 1, 1000, true, CrawlConfiguration.RenderMode.HTTP_ONLY, false),
        new CrawlConfiguration.Output(1, "main", List.of(), 500, 50, "test"), CrawlConfiguration.LoginConfiguration.defaults()));
    assertThatThrownBy(() -> ingestion.create(crate, source.getId(), "Often", config, IngestionJobMode.SCHEDULED, "0,30 * * * *"))
        .isInstanceOf(LimitExceededException.class).hasMessageContaining("60 minutes");
    var job = ingestion.create(crate, source.getId(), "Hourly", config, IngestionJobMode.SCHEDULED, "0 * * * *");

    // A full storage refuses a run, and says so.
    artifacts.put("crates/" + crate + "/x", new ByteArrayInputStream(new byte[2000]), 5000);
    store.write(new AccessRole(role.id(), role.name(), null, false, role.permissions(), Map.of(Limit.STORAGE_BYTES, 2000L), role.modelAccess(), Set.of(), true, Set.of(), Map.of(), List.of()));
    assertThatThrownBy(() -> ingestion.start(crate, source.getId(), job.getId())).isInstanceOf(LimitExceededException.class).hasMessageContaining("storage limit of 2.0 kB");
  }

  @Autowired tech.wenisch.contextcrate.service.SourceService sources;
  @Autowired tech.wenisch.contextcrate.service.IngestionService ingestion;

  private static void as(Runnable action) { action.run(); }

  @Test
  void filesFillTheStorageUpToTheLimitAndDeletingMakesRoom() throws Exception {
    hold(Map.of(Limit.STORAGE_BYTES, 1000L));
    UUID crate = crate(), other = crate();
    String first = "crates/" + crate + "/runs/a", second = "crates/" + other + "/runs/b";
    artifacts.put(first, new ByteArrayInputStream(new byte[600]), 5000);
    // Both crates count together, and a file that does not fit leaves nothing behind.
    assertThatThrownBy(() -> artifacts.put(second, new ByteArrayInputStream(new byte[401]), 5000)).isInstanceOf(LimitExceededException.class);
    assertThat(artifacts.exists(second)).isFalse();
    artifacts.put(second, new ByteArrayInputStream(new byte[400]), 5000);
    assertThat(permissions.storage(user.getId())).isEqualTo(1000);
    // Writing the same file again replaces it.
    artifacts.put(first, new ByteArrayInputStream(new byte[600]), 5000);
    artifacts.delete(first);
    assertThat(permissions.storage(user.getId())).isEqualTo(400);

    var limits = json(call("GET", "/api/v1/account/limits", mine(), null)).get("limits");
    for (var limit : limits) if (limit.get("limit").asText().equals("STORAGE_BYTES")) {
      assertThat(limit.get("used").asLong()).isEqualTo(400);
      assertThat(limit.get("value").asLong()).isEqualTo(1000);
    }
  }

  @Test
  void requestsPerMinuteAreAnswered429() throws Exception {
    hold(Map.of(Limit.REQUESTS_PER_MINUTE, 2L));
    UUID crate = crate();
    String path = "/api/v1/crates/" + crate + "/search?q=test";
    assertThat(call("GET", path, mine(), null).statusCode()).isEqualTo(200);
    assertThat(call("GET", path, mine(), null).statusCode()).isEqualTo(200);
    var refused = call("GET", path, mine(), null);
    assertThat(refused.statusCode()).isEqualTo(429);
    assertThat(refused.headers().firstValueAsLong("Retry-After").orElseThrow()).isBetween(1L, 61L);
    assertThat(refused.body()).contains("limit of 2");
    var page = call("GET", "/crates/" + crate + "/documents?contentQ=test", mine(), null);
    assertThat(page.statusCode()).isEqualTo(429);
    assertThat(page.body()).contains("Limit reached", "limit of 2");
    // The key of the crate counts for the user responsible for it.
    var key = apiKeys.createCrate(crate, "k", CrateMember.Role.VIEWER).token();
    assertThat(call("GET", path, "Bearer " + key, null).statusCode()).isEqualTo(429);
  }

  @Autowired UsageGuard usage;
  @Autowired tech.wenisch.contextcrate.service.CrateAccessService access;

  @Test
  void parallelRequestsAndDailyAnswersEndWithTheirLimit() throws Exception {
    hold(Map.of(Limit.PARALLEL_ANSWERS, 1L, Limit.ANSWERS_PER_DAY, 2L));
    UUID crate = crate();
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
        new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(user.getEmail(), "", List.of()));
    try {
      var running = usage.open(crate);
      assertThatThrownBy(() -> usage.open(crate)).isInstanceOf(LimitExceededException.class);
      running.countAnswer();
      running.close();
      running.close();
      try (var next = usage.open(crate)) {
        next.countAnswer();
        assertThatThrownBy(next::countAnswer).isInstanceOf(LimitExceededException.class).hasMessageContaining("limit of 2");
        assertThatThrownBy(() -> usage.open(crate)).isInstanceOf(LimitExceededException.class);
      }
      assertThat(usage.answersToday(user.getId())).isEqualTo(2);
    } finally {
      org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }
  }

  @Test
  void keysEndWithTheAccountOrTheRole() throws Exception {
    var role = hold(Map.of());
    UUID crate = crate();
    String personal = "Bearer " + apiKeys.createPersonal(user.getId(), "mine").token();
    String shared = "Bearer " + apiKeys.createCrate(crate, "crate", CrateMember.Role.VIEWER).token();
    String path = "/api/v1/crates/" + crate;
    assertThat(call("GET", path, personal, null).statusCode()).isEqualTo(200);
    assertThat(call("GET", path, shared, null).statusCode()).isEqualTo(200);

    store.write(new AccessRole(role.id(), role.name(), null, false, Set.of(), Map.of(), role.modelAccess(), Set.of(), true, Set.of(), Map.of(), List.of()));
    assertThat(call("GET", path, personal, null).statusCode()).isEqualTo(401);
    assertThat(call("GET", path, shared, null).statusCode()).isEqualTo(401);
    assertThatThrownBy(() -> apiKeys.createPersonal(user.getId(), "again")).isInstanceOf(LimitExceededException.class);

    store.write(role);
    assertThat(call("GET", path, personal, null).statusCode()).isEqualTo(200);
    user.enabled(false);
    users.saveAndFlush(user);
    assertThat(call("GET", path, personal, null).statusCode()).isEqualTo(401);
  }

  @Test
  void aSessionEndsWhenTheUserIsDisabled() throws Exception {
    hold(Map.of());
    var browser = new Browser(user.getEmail(), PASSWORD);
    assertThat(browser.get("/crates").statusCode()).isEqualTo(200);
    user.enabled(false);
    users.saveAndFlush(user);
    assertThat(browser.get("/crates").statusCode()).isNotEqualTo(200);
  }

  @Test
  void aRoleOpensACrateInEveryInterfaceUntilItIsDeleted() throws Exception {
    var owner = newUser();
    var crate = crates.saveAndFlush(new Crate(UUID.randomUUID(), "Handbook " + UUID.randomUUID(), null, owner.getId())).getId();
    jdbc.update("insert into crate_rag_settings(crate_id, strict_grounding, allow_client_history, inline_citations, structured_sources, retrieval_mode, retrieval_strategy, proposition_failure_policy, source_limit) values (?, false, true, true, true, 'lexical', 'standard', 'fail-indexing', 5)", crate);
    String api = "/api/v1/crates/" + crate;
    var role = hold(Map.of());
    assertThat(call("GET", api, mine(), null).statusCode()).isEqualTo(403);

    store.write(new AccessRole(role.id(), role.name(), null, false, role.permissions(), Map.of(), role.modelAccess(), Set.of(), true, Set.of(), Map.of(crate, CrateMember.Role.VIEWER), List.of()));
    assertThat(call("GET", api, mine(), null).statusCode()).isEqualTo(200);
    assertThat(call("PUT", api, mine(), Map.of("name", "X")).statusCode()).isEqualTo(403);
    assertThat(call("GET", "/crates/" + crate + "/documents", mine(), null).statusCode()).isEqualTo(200);
    assertThat(call("GET", "/api/v1/crates", mine(), null).body()).contains(crate.toString());
    String key = "Bearer " + apiKeys.createPersonal(user.getId(), "agent").token();
    assertThat(mcp(crate, key, "list_documents")).contains("Handbook");

    assertThat(call("DELETE", "/api/v1/admin/roles/" + role.id(), admin(), null).statusCode()).isEqualTo(204);
    assertThat(call("GET", api, mine(), null).statusCode()).isEqualTo(403);
  }

  @Autowired tech.wenisch.contextcrate.service.SharedModelService sharedModels;
  @Autowired tech.wenisch.contextcrate.evaluation.EvaluationSettingsService evaluation;

  @Test
  void aRoleNarrowsTheSharedModelsButKeepsAChosenOne() throws Exception {
    var judge = SharedModel.Kind.JUDGE;
    var mine = sharedModels.create(judge, "Allowed " + UUID.randomUUID(), "http://localhost:1/v1", "m", null, null, null, null, true, false);
    var other = sharedModels.create(judge, "Other " + UUID.randomUUID(), "http://localhost:1/v1", "m", null, null, null, null, true, false);
    var role = hold(Map.of());
    UUID crate = crate();
    store.write(new AccessRole(role.id(), role.name(), null, false, role.permissions(), Map.of(), AccessRole.ModelAccess.SELECTED, Set.of(mine.getId()), true, Set.of(), Map.of(), List.of()));

    assertThat(sharedModels.options(crate, judge, null)).extracting("id").contains(mine.getId()).doesNotContain(other.getId());
    assertThatThrownBy(() -> evaluation.updateJudge(crate, other.getId(), null, null, null, 60)).isInstanceOf(RuntimeException.class);
    evaluation.updateJudge(crate, mine.getId(), null, null, null, 60);

    store.write(new AccessRole(role.id(), role.name(), null, false, role.permissions(), Map.of(), AccessRole.ModelAccess.NONE, Set.of(), true, Set.of(), Map.of(), List.of()));
    assertThat(sharedModels.options(crate, judge, mine.getId())).extracting("id").containsExactly(mine.getId());
    evaluation.updateJudge(crate, mine.getId(), null, null, null, 90);
  }

  /** One tool call as an agent makes it, with the handshake before it. */
  private String mcp(UUID crate, String authorization, String tool) throws Exception {
    String session = null, answer = "";
    for (String message : List.of(
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"junit\",\"version\":\"1\"}}}",
        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":{}}}")) {
      var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/crates/" + crate + "/mcp")).timeout(java.time.Duration.ofSeconds(20))
          .header("Authorization", authorization).header("Accept", "application/json, text/event-stream").header("Content-Type", "application/json");
      if (session != null) request.header("Mcp-Session-Id", session);
      var response = plain.send(request.POST(HttpRequest.BodyPublishers.ofString(message)).build(), HttpResponse.BodyHandlers.ofInputStream());
      if (session == null) session = response.headers().firstValue("Mcp-Session-Id").orElse(null);
      // An event stream may stay open after the answer, so read only up to its data line.
      try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
        for (String line = reader.readLine(); line != null; line = reader.readLine())
          if (line.startsWith("data:") || line.startsWith("{")) { answer = line; break; }
      }
    }
    return answer;
  }

  @Test
  void theIdentityProviderChangesOnlyItsOwnAssignments() {
    var manual = hold(Map.of());
    var mapped = new AccessRole(UUID.randomUUID(), "Mapped " + UUID.randomUUID(), null, false, Set.of(), Map.of(), AccessRole.ModelAccess.ALL,
        Set.of(), true, Set.of(), Map.of(), List.of("Support-" + user.getId()));
    store.insert(mapped);

    roles.synchronize(user.getId(), List.of("/support-" + user.getId(), "unrelated"));
    assertThat(store.roleIds(user.getId())).containsExactlyInAnyOrder(manual.id(), mapped.id());
    roles.synchronize(user.getId(), List.of());
    assertThat(store.roleIds(user.getId())).containsExactly(manual.id());
  }

  @Test
  void administratorsManageRolesThroughTheApi() throws Exception {
    String name = "API " + UUID.randomUUID();
    var created = call("POST", "/api/v1/admin/roles", admin(), Map.of("name", name, "permissions", List.of("CREATE_CRATES", "BUILT_IN_STORAGE", "BUILT_IN_SEARCH"),
        "limits", Map.of("CRATES", 1), "modelAccess", "ALL", "allConnectors", true));
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    String id = json(created).get("id").asText();
    assertThat(call("POST", "/api/v1/admin/roles", admin(), Map.of("name", name.toUpperCase(Locale.ROOT))).statusCode()).isEqualTo(400);
    assertThat(call("POST", "/api/v1/admin/roles", admin(), Map.of("name", "Negative", "limits", Map.of("CRATES", -1))).statusCode()).isEqualTo(400);
    assertThat(call("DELETE", "/api/v1/admin/roles/" + AccessRole.DEFAULT_ID, admin(), null).statusCode()).isEqualTo(400);

    var assigned = call("PUT", "/api/v1/admin/users/" + user.getId() + "/roles", admin(), Map.of("roleIds", List.of(id)));
    assertThat(assigned.body()).contains(name, "\"manual\":true");
    assertThat(json(call("GET", "/api/v1/account/limits", mine(), null)).get("roles").get(0).asText()).isEqualTo(name);

    // Ordinary users can neither read nor change roles.
    assertThat(call("GET", "/api/v1/admin/roles", mine(), null).statusCode()).isEqualTo(403);
    assertThat(call("PUT", "/api/v1/admin/users/" + user.getId() + "/roles", mine(), Map.of("roleIds", List.of())).statusCode()).isEqualTo(403);

    // Reassigning a crate moves it into the other user's limits, and warns when it does not fit there.
    UUID first = crate();
    var other = newUser();
    UUID second = crates.saveAndFlush(new Crate(UUID.randomUUID(), "Other", null, other.getId())).getId();
    var moved = call("PUT", "/api/v1/admin/crates/" + second + "/responsible-user", admin(), Map.of("userId", user.getId()));
    assertThat(moved.statusCode()).isEqualTo(200);
    assertThat(moved.body()).contains("2 crates");
    assertThat(permissions.responsibleUser(first)).isEqualTo(permissions.responsibleUser(second)).isEqualTo(user.getId());
  }

  @Test
  void aCrateGrantNeedsAccessToTheCrate() throws Exception {
    UUID crate = crates.saveAndFlush(new Crate(UUID.randomUUID(), "Private", null, user.getId())).getId();
    var refused = call("POST", "/api/v1/admin/roles", admin(), Map.of("name", "Backdoor " + crate, "crates", Map.of(crate, "VIEWER")));
    assertThat(refused.statusCode()).isEqualTo(403);
    assertThat(refused.body()).contains("start an elevation");
  }

  /** Signs in with the login form and keeps the session, as a browser does. */
  private class Browser {
    private final HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

    Browser(String email, String password) throws Exception {
      var response = post("/login", "/login", Map.of("username", email, "password", password));
      assertThat(response.headers().firstValue("Location").orElse("")).doesNotContain("error");
    }

    HttpResponse<String> get(String path) throws Exception {
      return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Accept", "text/html").build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> post(String page, String action, Map<String, ?> fields) throws Exception {
      var token = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(get(page).body());
      assertThat(token.find()).isTrue();
      var body = new StringBuilder("_csrf=" + URLEncoder.encode(token.group(1), StandardCharsets.UTF_8));
      fields.forEach((name, value) -> { for (Object v : value instanceof List<?> list ? list : List.of(value))
        body.append('&').append(name).append('=').append(URLEncoder.encode(String.valueOf(v), StandardCharsets.UTF_8)); });
      return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + action)).header("Accept", "text/html")
          .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  @Test
  void thePagesShowRolesAndLimits() throws Exception {
    crate();
    var browser = new Browser(ADMIN, "admin");
    var fresh = browser.get("/admin/roles/new");
    assertThat(fresh.statusCode()).isEqualTo(200);
    assertThat(fresh.body()).contains("New role", "Additional members per crate", "Built-in storage per user (GB)", "Answers per day", "0 = unlimited");

    String name = "Support " + UUID.randomUUID();
    var fields = new HashMap<String, Object>(Map.of("name", name, "permissions", List.of("CREATE_CRATES", "BUILT_IN_STORAGE", "BUILT_IN_SEARCH"),
        "limit_CRATES", 1, "limit_STORAGE_BYTES", "0.1", "modelAccess", "NONE", "connectorAccess", "SELECTED", "connectors", "HTTPS", "oidcValues", "support\n/Helpdesk"));
    assertThat(browser.post("/admin/roles/new", "/admin/roles", fields).headers().firstValue("Location").orElse("")).contains("roleSaved");
    var role = store.all().values().stream().filter(r -> r.name().equals(name)).findFirst().orElseThrow();
    assertThat(role.limit(Limit.STORAGE_BYTES)).isEqualTo(100_000_000);
    assertThat(role.oidcValues()).containsExactlyInAnyOrder("support", "/Helpdesk");
    assertThat(role.connectors()).containsExactly(ConnectorType.HTTPS);

    // A refused form comes back as entered.
    fields.put("limit_CRATES", "-3");
    fields.put("name", name + " 2");
    var refused = browser.post("/admin/roles/new", "/admin/roles", fields);
    assertThat(refused.statusCode()).isEqualTo(200);
    assertThat(refused.body()).contains("must be 0 (unlimited) or more", "value=\"-3\"", name + " 2");

    browser.post("/admin/users/" + user.getId() + "/access", "/admin/users/" + user.getId() + "/access", Map.of("roleIds", role.id()));
    var access = browser.get("/admin/users/" + user.getId() + "/access").body();
    assertThat(access).contains(user.getEmail(), "100.0 MB", "From role", name);
    assertThat(browser.get("/admin/roles/" + role.id()).body()).contains("1 user", "Delete role", "value=\"0.1\"");
    assertThat(browser.get("/admin/roles/" + AccessRole.DEFAULT_ID).body()).contains("applies to every user without another role").doesNotContain("Delete role");
    var panel = browser.get("/admin");
    assertThat(panel.statusCode()).isEqualTo(200);
    assertThat(panel.body()).contains("0.1 GB", "Reassign", "Permissions and limits", user.getEmail(), "support, /Helpdesk".split(",")[0]);

    var own = call("GET", "/account/limits", mine(), null);
    assertThat(own.statusCode()).isEqualTo(200);
    assertThat(own.body()).contains("My limits", name, "Crates per user").doesNotContain("From role");
    assertThat(call("GET", "/account/api-keys", mine(), null).body()).contains("does not allow personal API keys").doesNotContain("Create API key");
    assertThat(call("GET", "/crates", mine(), null).body()).contains("You have reached your limit of 1 crate");
    UUID crate = jdbc.queryForObject("select id from crate where responsible_user_id = ?", UUID.class, user.getId());
    for (String page : List.of("/settings", "/evaluation", "/api-keys", "/permissions", "/sources/new"))
      assertThat(call("GET", "/crates/" + crate + page, mine(), null).statusCode()).as(page).isEqualTo(200);
    assertThat(call("GET", "/crates/" + crate + "/settings", mine(), null).body()).contains("does not allow a knowledge graph", "does not allow system prompts");
    assertThat(call("GET", "/crates/" + crate + "/sources/new", mine(), null).body()).contains("value=\"HTTPS\"").doesNotContain("value=\"GIT\"");

    assertThat(browser.post("/admin/roles/" + role.id(), "/admin/roles/" + role.id() + "/delete", Map.of()).headers().firstValue("Location").orElse("")).contains("roleDeleted");
    assertThat(permissions.forUser(user).roles()).containsExactly("Default");
  }
}
