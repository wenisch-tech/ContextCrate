package tech.wenisch.contextcrate;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.BooleanSupplier;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.index.SearchIndex;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.service.IngestionConfigurationCodec;
import tech.wenisch.contextcrate.service.IngestionService;
import tech.wenisch.contextcrate.service.SourceService;

/** The whole way of a bucket, against a stand-in that answers the two S3 calls used: list and get. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:object-storage;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
    "contextcrate.crawler.allow-private-networks=true",
    "contextcrate.worker.poll-delay-ms=20",
    "contextcrate.embeddings.enabled=false",
    "contextcrate.artifacts.path=target/s3-data/artifacts",
    "contextcrate.index.path=target/s3-data/index"})
@ActiveProfiles("standalone")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ObjectStorageIntegrationTest {
  private static final Map<String, byte[]> BUCKET = new ConcurrentSkipListMap<>();
  private static final Set<String> SIGNATURES = Collections.synchronizedSet(new HashSet<>());
  private static volatile boolean deny;
  private static HttpServer server;

  @Autowired SourceService sources;
  @Autowired IngestionService ingestion;
  @Autowired NormalizedDocumentRepository documents;
  @Autowired IngestionRunRepository runs;
  @Autowired AcquisitionRecordRepository acquisitions;
  @Autowired SourceItemRepository items;
  @Autowired SearchIndex index;
  @Autowired IngestionConfigurationCodec codec;

  private static UUID sourceId;

  @BeforeAll
  static void start() throws Exception {
    // The database is new on every run, so the search index on disk has to be too.
    org.springframework.util.FileSystemUtils.deleteRecursively(java.nio.file.Path.of("target/s3-data"));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      String authorization = exchange.getRequestHeaders().getFirst("Authorization");
      SIGNATURES.add(authorization == null ? "anonymous" : authorization.substring(0, authorization.indexOf('/')));
      String path = exchange.getRequestURI().getPath();
      String query = Objects.toString(exchange.getRequestURI().getRawQuery(), "");
      byte[] body;
      int status = 200;
      if (deny) {
        status = 403;
        body = "<Error><Code>AccessDenied</Code></Error>".getBytes(StandardCharsets.UTF_8);
      } else if (query.contains("list-type=2")) {
        body = listing(parameters(query)).getBytes(StandardCharsets.UTF_8);
      } else {
        body = BUCKET.get(path.substring("/bucket/".length()));
        if (body == null) { status = 404; body = new byte[0]; }
      }
      exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
      if (body.length > 0) exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
  }

  @AfterAll
  static void stop() { server.stop(0); }

  private static Map<String, String> parameters(String query) {
    Map<String, String> values = new HashMap<>();
    for (String pair : query.split("&")) {
      String[] parts = pair.split("=", 2);
      values.put(parts[0], parts.length < 2 ? "" : URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
    }
    return values;
  }

  /** Two keys per page, so that a listing needs several requests. */
  private static String listing(Map<String, String> query) {
    String prefix = query.getOrDefault("prefix", ""), after = query.getOrDefault("continuation-token", "");
    List<String> keys = BUCKET.keySet().stream().filter(k -> k.startsWith(prefix) && k.compareTo(after) > 0).toList();
    var xml = new StringBuilder("<ListBucketResult><IsTruncated>").append(keys.size() > 2).append("</IsTruncated>");
    for (String key : keys.stream().limit(2).toList())
      xml.append("<Contents><Key>").append(key).append("</Key><Size>").append(BUCKET.get(key).length).append("</Size></Contents>");
    if (keys.size() > 2) xml.append("<NextContinuationToken>").append(keys.get(1)).append("</NextContinuationToken>");
    return xml.append("</ListBucketResult>").toString();
  }

  @Test
  @Order(1)
  void readsEveryFolderAndFormatAndSkipsWhatItCannotRead() throws Exception {
    put("docs/readme.md", "# Handbook\n\nThe marmot policy is in this handbook.".getBytes(StandardCharsets.UTF_8));
    put("docs/deep/er/page.html", "<html><head><title>Page</title></head><body><main><h1>Otter</h1><p>The otter procedure.</p></main></body></html>".getBytes(StandardCharsets.UTF_8));
    put("docs/reports/badger.pdf", pdf("The badger figures"));
    put("docs/reports/heron.docx", docx("The heron contract"));
    put("docs/reports/lynx.xlsx", xlsx("The lynx inventory"));
    put("docs/reports/stoat.pptx", pptx("The stoat roadmap"));
    put("docs/broken.pdf", "%PDF-1.7 cut off".getBytes(StandardCharsets.UTF_8));
    put("docs/archive.bin", new byte[] {0, 1, 2});
    put("docs/huge.txt", "x".repeat(200_000).getBytes(StandardCharsets.UTF_8));
    put("docs/drafts/secret.md", "An excluded draft.".getBytes(StandardCharsets.UTF_8));
    put("docs-old/outside.md", "Outside the folder.".getBytes(StandardCharsets.UTF_8));

    var source = sources.create(CrateIds.LEGACY, "Bucket", null, ConnectorType.S3, SourceConfiguration.s3(
        new SourceConfiguration.ObjectStorage("http://127.0.0.1:" + server.getAddress().getPort(), "", "bucket", "/docs", true)));
    sourceId = source.getId();
    UUID run = run("key", "secret");

    assertThat(current()).containsExactlyInAnyOrder("s3://bucket/docs/readme.md", "s3://bucket/docs/deep/er/page.html",
        "s3://bucket/docs/reports/badger.pdf", "s3://bucket/docs/reports/heron.docx", "s3://bucket/docs/reports/lynx.xlsx",
        "s3://bucket/docs/reports/stoat.pptx");
    for (String word : new String[] {"marmot", "otter", "badger", "heron", "lynx", "stoat"})
      await(() -> !hits(word).isEmpty(), word);
    assertThat(acquisitions.findTop100ByRunIdOrderByFetchedAtDesc(run))
        .filteredOn(a -> a.getErrorMessage() != null)
        .extracting(AcquisitionRecord::getRequestedLocator)
        .containsExactlyInAnyOrder("docs/broken.pdf", "docs/archive.bin", "docs/huge.txt");
    assertThat(SIGNATURES).containsExactly("AWS4-HMAC-SHA256 Credential=key");
  }

  @Test
  @Order(2)
  void aVanishedObjectLeavesTheSearchAndCountsAsNewWhenItReturns() throws Exception {
    byte[] handbook = BUCKET.remove("docs/readme.md");
    run("", "");

    assertThat(current()).doesNotContain("s3://bucket/docs/readme.md").hasSize(5);
    assertThat(hits("marmot")).isEmpty();
    assertThat(SIGNATURES).contains("anonymous");

    BUCKET.put("docs/readme.md", handbook);
    run("", "");

    assertThat(current()).contains("s3://bucket/docs/readme.md").hasSize(6);
    await(() -> !hits("marmot").isEmpty(), "marmot again");
  }

  @Test
  @Order(3)
  void aFailedListingRemovesNothing() throws Exception {
    deny = true;
    try {
      var job = job("", "");
      var run = ingestion.start(CrateIds.LEGACY, sourceId, job);
      await(() -> items.countByRunIdAndStatus(run.getId(), PipelineTypes.FrontierStatus.FAILED) == 1, "failed fetch");
      assertThat(current()).hasSize(6);
      ingestion.status(CrateIds.LEGACY, run.getId(), PipelineTypes.RunStatus.CANCELLED);
    } finally {
      deny = false;
    }
  }

  @Test
  @Order(4)
  void aSwitchedOffTypeIsNotReadAndWhatIsIndexedStays() throws Exception {
    put("docs/later.md", "A later note.".getBytes(StandardCharsets.UTF_8));
    put("docs/later.pdf", pdf("A later report"));
    var configuration = ingestion.requireJob(CrateIds.LEGACY, sourceId, job("", ""));
    UUID id = ingestion.create(CrateIds.LEGACY, sourceId, "No PDF " + UUID.randomUUID(),
        codec.read(configuration.getConfigurationJson(), ConnectorType.S3)
            .withExcludedTypes(List.of(FileType.PDF))).getId();

    var run = ingestion.start(CrateIds.LEGACY, sourceId, id);
    await(() -> runs.findById(run.getId()).orElseThrow().getStatus() != PipelineTypes.RunStatus.RUNNING, "run end");

    assertThat(current()).contains("s3://bucket/docs/later.md", "s3://bucket/docs/reports/badger.pdf")
        .doesNotContain("s3://bucket/docs/later.pdf");
  }

  private UUID job(String access, String secret) {
    return ingestion.create(CrateIds.LEGACY, sourceId, "Read " + UUID.randomUUID(), IngestionConfiguration.s3(
        new IngestionConfiguration.ObjectStorage(access, secret, List.of("**"), List.of("drafts/"), 100, 100_000,
            new CrawlConfiguration.Output(1, "", List.of(), 500, 50, "default"), false))).getId();
  }

  private UUID run(String access, String secret) throws Exception {
    var run = ingestion.start(CrateIds.LEGACY, sourceId, job(access, secret));
    await(() -> runs.findById(run.getId()).orElseThrow().getStatus() != PipelineTypes.RunStatus.RUNNING, "run end");
    await(() -> documents.findByCrateIdAndSourceIdAndCurrentVersionTrue(CrateIds.LEGACY, sourceId).stream()
        .allMatch(NormalizedDocument::isIndexed), "indexing");
    return run.getId();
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

  private static void await(BooleanSupplier condition, String what) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("Timed out waiting for " + what);
      Thread.sleep(50);
    }
  }

  private static void put(String key, byte[] content) { BUCKET.put(key, content); }

  private static byte[] pdf(String text) throws Exception {
    try (var document = new PDDocument(); var out = new ByteArrayOutputStream()) {
      var page = new PDPage();
      document.addPage(page);
      try (var content = new PDPageContentStream(document, page)) {
        content.beginText();
        content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
        content.newLineAtOffset(50, 700);
        content.showText(text);
        content.endText();
      }
      document.save(out);
      return out.toByteArray();
    }
  }

  private static byte[] docx(String text) throws Exception {
    try (var document = new XWPFDocument(); var out = new ByteArrayOutputStream()) {
      document.createParagraph().createRun().setText(text);
      document.write(out);
      return out.toByteArray();
    }
  }

  private static byte[] xlsx(String text) throws Exception {
    try (var workbook = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
      workbook.createSheet("Stock").createRow(0).createCell(0).setCellValue(text);
      workbook.write(out);
      return out.toByteArray();
    }
  }

  private static byte[] pptx(String text) throws Exception {
    try (var slides = new XMLSlideShow(); var out = new ByteArrayOutputStream()) {
      slides.createSlide().createTextBox().setText(text);
      slides.write(out);
      return out.toByteArray();
    }
  }
}
