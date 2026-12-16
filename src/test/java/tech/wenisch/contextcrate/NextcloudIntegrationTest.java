package tech.wenisch.contextcrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tech.wenisch.contextcrate.backup.CratePortableService;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.index.SearchIndex;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.service.IngestionService;
import tech.wenisch.contextcrate.service.SourceService;

/** The whole way of a Nextcloud folder, against a stand-in that answers the WebDAV requests used. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.url=jdbc:h2:mem:nextcloud;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
    "contextcrate.crawler.allow-private-networks=true",
    "contextcrate.worker.poll-delay-ms=20",
    "contextcrate.embeddings.enabled=false",
    "contextcrate.artifacts.path=target/nextcloud-data/artifacts",
    "contextcrate.index.path=target/nextcloud-data/index"})
@ActiveProfiles("standalone")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NextcloudIntegrationTest {
  private static final String PASSWORD = "app-pass-word";
  /** Signs in as "alice", but the files are stored under another user id. */
  private static final String FILES = "/nc/remote.php/dav/files/uid 7";
  private static final Map<String, byte[]> CLOUD = new ConcurrentSkipListMap<>();
  private static final Set<String> CREDENTIALS = Collections.synchronizedSet(new HashSet<>());
  private static volatile String brokenFolder;
  private static HttpServer server;
  private static String url;
  private static UUID sourceId;

  @Autowired SourceService sources;
  @Autowired IngestionService ingestion;
  @Autowired CratePortableService portable;
  @Autowired NormalizedDocumentRepository documents;
  @Autowired IngestionRunRepository runs;
  @Autowired IngestionJobRepository jobs;
  @Autowired SourceRepository sourceRepository;
  @Autowired AcquisitionRecordRepository acquisitions;
  @Autowired SourceItemRepository items;
  @Autowired SearchIndex index;

  @LocalServerPort int port;
  private final HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

  @BeforeAll
  static void start() throws Exception {
    // The database is new on every run, so the search index on disk has to be too.
    org.springframework.util.FileSystemUtils.deleteRecursively(java.nio.file.Path.of("target/nextcloud-data"));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/nc/", exchange -> {
      String authorization = exchange.getRequestHeaders().getFirst("Authorization");
      String path = exchange.getRequestURI().getPath().replaceAll("/+$", "");
      byte[] body = new byte[0];
      int status = 200;
      if (authorization == null || !authorization.equals("Basic " + basic("alice", PASSWORD))) {
        status = 401;
      } else {
        CREDENTIALS.add(authorization);
        if (exchange.getRequestMethod().equals("PROPFIND")) {
          String answer = propfind(path, exchange.getRequestHeaders().getFirst("Depth"));
          status = answer == null ? 404 : 207;
          if (brokenFolder != null && path.equals(FILES + "/" + brokenFolder)) { status = 500; answer = null; }
          if (answer != null) body = answer.getBytes(StandardCharsets.UTF_8);
        } else {
          body = CLOUD.get(path.substring(FILES.length() + 1));
          if (body == null) { status = 404; body = new byte[0]; }
        }
      }
      exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
      if (body.length > 0) exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
    url = "http://127.0.0.1:" + server.getAddress().getPort() + "/nc";
  }

  @AfterAll
  static void stop() { server.stop(0); }

  private static String propfind(String path, String depth) {
    var xml = new StringBuilder("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">");
    if (path.equals("/nc/remote.php/dav"))
      return xml.append("<d:response><d:href>/nc/remote.php/dav/</d:href><d:propstat><d:prop><d:current-user-principal>")
          .append("<d:href>/nc/remote.php/dav/principals/users/uid%207/</d:href>")
          .append("</d:current-user-principal></d:prop></d:propstat></d:response></d:multistatus>").toString();
    if (!path.startsWith(FILES) || !"1".equals(depth)) return null;
    String folder = path.substring(FILES.length()).replaceFirst("^/", "");
    String below = folder.isEmpty() ? "" : folder + "/";
    Set<String> folders = new TreeSet<>(), names = new TreeSet<>();
    for (String file : CLOUD.keySet()) {
      if (!file.startsWith(below)) continue;
      String rest = file.substring(below.length());
      if (rest.contains("/")) folders.add(rest.substring(0, rest.indexOf('/')));
      else names.add(rest);
    }
    if (!folder.isEmpty() && folders.isEmpty() && names.isEmpty()) return null;
    entry(xml, folder, true, 0);
    for (String name : folders) entry(xml, below + name, true, 0);
    for (String name : names) entry(xml, below + name, false, CLOUD.get(below + name).length);
    return xml.append("</d:multistatus>").toString();
  }

  private static void entry(StringBuilder xml, String path, boolean folder, int size) {
    var href = new StringBuilder("/nc/remote.php/dav/files/uid%207");
    for (String segment : path.split("/"))
      if (!segment.isEmpty()) href.append('/').append(encode(segment).replace("+", "%20"));
    xml.append("<d:response><d:href>").append(href).append(folder ? "/" : "").append("</d:href><d:propstat><d:prop>")
        .append("<d:resourcetype>").append(folder ? "<d:collection/>" : "").append("</d:resourcetype>");
    if (!folder) xml.append("<d:getcontentlength>").append(size).append("</d:getcontentlength>");
    xml.append("</d:prop></d:propstat></d:response>");
  }

  @Test
  @Order(1)
  void theFolderBrowserListsSubfoldersAndRefusesWrongLogins() throws Exception {
    put("Team Docs/readme.md", "# Handbook\n\nThe marmot policy is in this handbook.");
    put("Team Docs/Über uns/a+b #1.md", "The otter procedure.");
    put("Team Docs/Über uns/deeper/notes.txt", "The badger figures.");
    put("Team Docs/drafts/secret.md", "An excluded draft.");
    put("Team Docs/huge.txt", "x".repeat(200_000));
    CLOUD.put("Team Docs/archive.bin", new byte[] {0, 1, 2});
    put("Private/outside.md", "Outside the folder.");

    String path = "/crates/" + CrateIds.LEGACY + "/sources";
    String form = page(path + "/new").body();
    assertThat(form).contains("nextcloudFolders", "ncPassword", path + "/nextcloud/folders");
    var token = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(form);
    assertThat(token.find()).isTrue();

    var root = browse(token.group(1), url + "/apps/files/?dir=/x", PASSWORD, "", null);
    assertThat(root.statusCode()).isEqualTo(200);
    assertThat(root.body()).contains("\"Team Docs\"", "\"Private\"");
    var below = browse(token.group(1), url, PASSWORD, "/Team Docs/", null);
    assertThat(below.body()).contains("Team Docs/Über uns", "drafts").doesNotContain("readme.md");
    var wrong = browse(token.group(1), url, "nope", "", null);
    assertThat(wrong.statusCode()).isEqualTo(400);
    assertThat(wrong.body()).contains("check the user name and app password");
    assertThat(browse("not-the-token", url, PASSWORD, "", null).statusCode()).isEqualTo(403);

    sourceId = sources.create(CrateIds.LEGACY, "Cloud", null, ConnectorType.NEXTCLOUD,
        configuration(url, "alice", PASSWORD, "/Team Docs/")).getId();
    // An existing source browses with its stored password, but only for the server it was stored with.
    assertThat(browse(token.group(1), url, "", "", sourceId).body()).contains("\"Team Docs\"");
    assertThat(browse(token.group(1), url.replace("127.0.0.1", "localhost"), "", "", sourceId).statusCode())
        .isEqualTo(400);
  }

  @Test
  @Order(2)
  @org.springframework.security.test.context.support.WithMockUser(username = "admin@contextcrate.local", roles = "ADMIN")
  void readsTheChosenFolderWithoutLettingThePasswordOut(@TempDir Path temp) throws Exception {
    UUID run = run();

    assertThat(current()).containsExactlyInAnyOrder(identity("Team%20Docs/readme.md"),
        identity("Team%20Docs/%C3%9Cber%20uns/a%2Bb%20%231.md"),
        identity("Team%20Docs/%C3%9Cber%20uns/deeper/notes.txt"));
    for (String word : new String[] {"marmot", "otter", "badger"}) await(() -> !hits(word).isEmpty(), word);
    assertThat(acquisitions.findTop100ByRunIdOrderByFetchedAtDesc(run))
        .filteredOn(a -> a.getErrorMessage() != null)
        .extracting(AcquisitionRecord::getRequestedLocator)
        .containsExactlyInAnyOrder("Team Docs/archive.bin", "Team Docs/huge.txt");

    assertThat(runs.findById(run).orElseThrow().getSourceConfigurationJson()).contains("Team Docs")
        .doesNotContain(PASSWORD);
    String api = page("/api/v1/crates/" + CrateIds.LEGACY + "/sources/" + sourceId).body();
    assertThat(api).contains("\"tokenConfigured\":true").doesNotContain(PASSWORD);
    String base = "/crates/" + CrateIds.LEGACY + "/sources/" + sourceId;
    for (String view : new String[] {base, base + "/edit", base + "/ingestion-jobs/new",
        base + "/ingestion-jobs/" + jobs.findBySourceIdOrderByCreatedAtDesc(sourceId).getFirst().getId() + "/edit",
        "/crates/" + CrateIds.LEGACY + "/sources", "/crates/" + CrateIds.LEGACY + "/runs/" + run}) {
      var response = page(view);
      assertThat(response.statusCode()).as(view).isEqualTo(200);
      assertThat(response.body()).as(view).doesNotContain(PASSWORD);
    }

    Path bundle = temp.resolve("crate.zip");
    portable.exportTo(CrateIds.LEGACY, bundle, false);
    try (var zip = new ZipInputStream(Files.newInputStream(bundle))) {
      while (zip.getNextEntry() != null)
        assertThat(new String(zip.readAllBytes(), StandardCharsets.UTF_8)).doesNotContain(PASSWORD);
    }
    var imported = portable.importFrom(bundle);
    assertThat(jobs.findByCrateIdOrderByCreatedAtDesc(imported.crateId())).isNotEmpty()
        .noneMatch(IngestionJob::isEnabled);
  }

  @Test
  @Order(3)
  void deletedAndRenamedFilesLeaveTheSearch() throws Exception {
    CLOUD.remove("Team Docs/readme.md");
    CLOUD.put("Team Docs/renamed.txt", CLOUD.remove("Team Docs/Über uns/deeper/notes.txt"));
    run();

    assertThat(current()).containsExactlyInAnyOrder(identity("Team%20Docs/renamed.txt"),
        identity("Team%20Docs/%C3%9Cber%20uns/a%2Bb%20%231.md"));
    assertThat(hits("marmot")).isEmpty();
  }

  @Test
  @Order(4)
  void aFolderThatCannotBeListedRemovesNothing() throws Exception {
    CLOUD.remove("Team Docs/renamed.txt");
    brokenFolder = "Team Docs/Über uns";
    try {
      var run = ingestion.start(CrateIds.LEGACY, sourceId, job());
      await(() -> items.countByRunIdAndStatus(run.getId(), PipelineTypes.FrontierStatus.FAILED) == 1, "failed fetch");
      assertThat(current()).hasSize(2);
      ingestion.status(CrateIds.LEGACY, run.getId(), PipelineTypes.RunStatus.CANCELLED);
    } finally {
      brokenFolder = null;
    }
  }

  @Test
  @Order(5)
  void aBlankPasswordIsKeptOnlyForTheSameServerAndUser() {
    sources.update(CrateIds.LEGACY, sourceId, "Cloud renamed", null, configuration(url, "alice", "", "Private"), true);
    assertThat(sourceRepository.findById(sourceId).orElseThrow().getConfigurationJson())
        .contains(PASSWORD, "Private");

    for (var changed : new SourceConfiguration[] {configuration(url, "bob", "", ""),
        configuration("http://elsewhere.invalid", "alice", "", "")})
      assertThatThrownBy(() -> sources.update(CrateIds.LEGACY, sourceId, "Cloud", null, changed, true))
          .isInstanceOf(IllegalArgumentException.class);
  }

  private static SourceConfiguration configuration(String server, String user, String password, String folder) {
    return SourceConfiguration.nextcloud(new SourceConfiguration.Nextcloud(server, user, password, folder, false));
  }

  private UUID job() {
    return ingestion.create(CrateIds.LEGACY, sourceId, "Read " + UUID.randomUUID(), IngestionConfiguration.nextcloud(
        new IngestionConfiguration.Nextcloud(List.of("**"), List.of("drafts/"), 100, 100_000,
            new CrawlConfiguration.Output(1, "", List.of(), 500, 50, "default")))).getId();
  }

  private UUID run() throws Exception {
    var run = ingestion.start(CrateIds.LEGACY, sourceId, job());
    await(() -> runs.findById(run.getId()).orElseThrow().getStatus() != PipelineTypes.RunStatus.RUNNING, "run end");
    await(() -> documents.findByCrateIdAndSourceIdAndCurrentVersionTrue(CrateIds.LEGACY, sourceId).stream()
        .allMatch(NormalizedDocument::isIndexed), "indexing");
    return run.getId();
  }

  private static String identity(String path) {
    return url + "/remote.php/dav/files/uid%207/" + path;
  }

  private List<String> current() {
    return documents.findByCrateIdAndSourceIdAndCurrentVersionTrue(CrateIds.LEGACY, sourceId).stream()
        .map(NormalizedDocument::getSourceUri).toList();
  }

  private List<?> hits(String word) {
    try {
      return index.search(new SearchIndex.SearchRequest(CrateIds.LEGACY, word, 10, null, "chunk")).hits();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .header("Authorization", "Basic " + basic("admin@contextcrate.local", "admin"));
  }

  private HttpResponse<String> page(String path) throws Exception {
    return client.send(request(path).header("Accept", path.startsWith("/api") ? "application/json" : "text/html")
        .build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> browse(String token, String server, String password, String folder, UUID source)
      throws Exception {
    String body = "_csrf=" + encode(token) + "&url=" + encode(server) + "&username=alice&password=" + encode(password)
        + "&folder=" + encode(folder) + (source == null ? "" : "&sourceId=" + source);
    return client.send(request("/crates/" + CrateIds.LEGACY + "/sources/nextcloud/folders")
        .header("Accept", "application/json").header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
  }

  private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }

  private static String basic(String user, String password) {
    return Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
  }

  private static void await(BooleanSupplier condition, String what) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("Timed out waiting for " + what);
      Thread.sleep(50);
    }
  }

  private static void put(String path, String content) { CLOUD.put(path, content.getBytes(StandardCharsets.UTF_8)); }
}
