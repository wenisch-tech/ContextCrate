package tech.wenisch.contextcrate.service;

import static tech.wenisch.contextcrate.domain.PipelineTypes.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tech.wenisch.contextcrate.crawl.UrlPolicy;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.queue.*;
import tech.wenisch.contextcrate.service.chunking.*;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.storage.*;

@Service
public class DocumentParser {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DocumentParser.class);
  private tech.wenisch.contextcrate.role.PermissionService permissions;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setPermissions(tech.wenisch.contextcrate.role.PermissionService permissions) { this.permissions = permissions; }

  private final AcquisitionRecordRepository acquisitions;
  private final IngestionRunRepository runs;
  private final NormalizedDocumentRepository documents;
  private final DocumentChunkRepository chunks;
  private final SourceItemRepository items;
  private final ArtifactStore artifacts;
  private final IngestionService ingestion;
  private final UrlPolicy urls;
  private final PipelineQueue queue;
  private final ExtractionService extraction;
  private final ObjectMapper mapper;
  private final RuntimeProviderSettings providers;
  private tech.wenisch.contextcrate.metrics.CrateMetrics cm = tech.wenisch.contextcrate.metrics.CrateMetrics.noop();
  private tech.wenisch.contextcrate.answer.RagSettingsService ragSettings;
  private DocumentImageRepository imageRows;
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setImageSupport(tech.wenisch.contextcrate.answer.RagSettingsService rag, DocumentImageRepository images) {
    this.ragSettings = rag;
    this.imageRows = images;
  }
  private tech.wenisch.contextcrate.embedding.EmbeddingProvider embeddings;
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setEmbeddings(tech.wenisch.contextcrate.embedding.EmbeddingProvider embeddings) { this.embeddings = embeddings; }

  private IndexingLimiter limiter = IndexingLimiter.unlimited();

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setLimiter(IndexingLimiter limiter) { this.limiter = limiter; }
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setMetrics(tech.wenisch.contextcrate.metrics.CrateMetrics metrics) { this.cm = metrics; }

  public DocumentParser(AcquisitionRecordRepository acquisitions, IngestionRunRepository runs,
      NormalizedDocumentRepository documents, DocumentChunkRepository chunks,
      SourceItemRepository items, ArtifactStore artifacts, IngestionService ingestion,
      UrlPolicy urls, PipelineQueue queue, ExtractionService extraction, ObjectMapper mapper,
      RuntimeProviderSettings providers) {
    this.acquisitions = acquisitions;
    this.runs = runs;
    this.documents = documents;
    this.chunks = chunks;
    this.items = items;
    this.artifacts = artifacts;
    this.ingestion = ingestion;
    this.urls = urls;
    this.queue = queue;
    this.extraction = extraction;
    this.mapper = mapper;
    this.providers = providers;
  }

  @Transactional
  public void parse(PipelinePayload payload) throws Exception {
    AcquisitionRecord acquisition = acquisitions.findById(payload.entityId()).orElseThrow();
    IngestionRun run = runs.findById(payload.runId()).orElseThrow();
    if (payload.crateId() != null && (!payload.crateId().equals(acquisition.getCrateId())
        || !payload.crateId().equals(run.getCrateId())))
      throw new IllegalArgumentException("Pipeline message crosses crate boundary");
    if (acquisition.getArtifactKey() == null) return;

    byte[] raw;
    try (var input = artifacts.open(acquisition.getArtifactKey())) {
      raw = input.readAllBytes();
    }
    ConnectorType connector = ingestion.connector(run);
    if (connector == ConnectorType.GIT) {
      var config = ingestion.jobConfiguration(run).git();
      Map<String, Object> origin = new LinkedHashMap<>();
      origin.put("connector", "GIT");
      origin.put("requestedRef", config.ref());
      origin.put("resolvedRevision", Objects.toString(run.getResolvedRevision(), ""));
      parseText(run, acquisition, raw, new Files(origin, config.output()));
    } else if (connector == ConnectorType.S3) {
      parseFile(run, acquisition, raw, connector, ingestion.jobConfiguration(run).objectStorage().output());
    } else if (connector == ConnectorType.NEXTCLOUD) {
      parseFile(run, acquisition, raw, connector, ingestion.jobConfiguration(run).nextcloud().output());
    } else {
      parseHtml(run, acquisition, raw);
    }
    // Every run stores its own copies. One that did not become a document (unchanged, empty or refused) is not kept,
    // otherwise a scheduled job would fill the storage. After the commit: until then this message may be repeated.
    if (!documents.existsByAcquisitionId(acquisition.getId())) discard(acquisition);
  }

  private void discard(AcquisitionRecord acquisition) {
    String key = acquisition.getArtifactKey();
    acquisition.discardArtifact();
    acquisitions.save(acquisition);
    Runnable delete = () -> {
      try {
        artifacts.delete(key);
      } catch (Exception e) {
        log.warn("Could not delete the unused copy {}: {}", key, e.toString());
      }
    };
    if (!TransactionSynchronizationManager.isSynchronizationActive()) delete.run();
    else TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override public void afterCommit() { delete.run(); }
    });
  }

  /** What differs between the connectors that deliver files: what they record about them, and how to chunk. */
  private record Files(Map<String, Object> origin, CrawlConfiguration.Output output) {}

  /** A file of a bucket or a Nextcloud: web pages, PDF and Office files are read as markup, the rest like repository files. */
  private void parseFile(IngestionRun run, AcquisitionRecord acquisition, byte[] raw, ConnectorType connector,
      CrawlConfiguration.Output output) throws Exception {
    Map<String, Object> origin = new LinkedHashMap<>();
    origin.put("connector", connector.name());
    var files = new Files(origin, output);
    String type = acquisition.getContentType();
    String path = acquisition.getRequestedLocator();
    if (type.startsWith("text/html")) {
      var page = Jsoup.parse(new String(raw, StandardCharsets.UTF_8), "");
      page.select("script,style,nav,footer,aside").remove();
      parseMarkup(run, acquisition, preferredRoot(page), blankToNull(page.title()), "html",
          imageOptions(run), files);
    } else if (type.startsWith("application/")) {
      OfficeTextExtractor.Extracted extracted;
      try {
        extracted = OfficeTextExtractor.extract(raw, filename(path));
      } catch (OfficeTextExtractor.UnreadableFileException e) {
        // Damaged or password protected: trying again cannot help, so the run page says why.
        acquisition.failure(FetchOutcome.FAILED, e.getMessage());
        acquisitions.save(acquisition);
        return;
      }
      parseMarkup(run, acquisition, Jsoup.parse(extracted.xhtml()).body(), extracted.title(), "document",
          ImageFilter.Options.disabled(), files);
    } else {
      parseText(run, acquisition, raw, files);
    }
  }

  private void parseMarkup(IngestionRun run, AcquisitionRecord acquisition, Element root, String title,
      String format, ImageFilter.Options imageOptions, Files files) throws Exception {
    HtmlBlocks.Result structure = HtmlBlocks.parse(root);
    ImageFilter.Outcome images = ImageFilter.apply(structure.blocks(), imageOptions,
        url -> url != null && url.matches("(?i)^https?://.+") ? url : null);
    String body = BlockPacker.body(images.blocks());
    if (body.isBlank()) return;
    Packed packed = pack(run, images.blocks(), files.output());
    Map<String, Object> meta = new LinkedHashMap<>(files.origin());
    meta.put("path", acquisition.getRequestedLocator());
    meta.put("format", format);
    meta.put("headings", structure.headings());
    packed.describe(meta);
    persist(run, acquisition, acquisition.getFinalLocator(),
        title == null ? filename(acquisition.getRequestedLocator()) : title, null, null, null, body,
        mapper.writeValueAsString(meta), packed.drafts(), files.output(), images, false, packed.fingerprint());
  }

  private void parseHtml(IngestionRun run, AcquisitionRecord acquisition, byte[] raw)
      throws Exception {
    CrawlConfiguration config = ingestion.effectiveWeb(run);
    String html = new String(raw, Charset.forName(
        acquisition.getCharset() == null ? "UTF-8" : acquisition.getCharset()));
    org.jsoup.nodes.Document page = Jsoup.parse(html, acquisition.getFinalLocator());
    int scriptCount = page.select("script").size();
    for (String selector : config.output().removeSelectors()) page.select(selector).remove();
    Element root = config.output().contentSelector().isBlank()
        ? preferredRoot(page) : page.selectFirst(config.output().contentSelector());
    if (root == null) root = page.body();
    HtmlBlocks.Result structure = root == null
        ? new HtmlBlocks.Result(List.of(), List.of()) : HtmlBlocks.parse(root);
    ImageFilter.Outcome images = ImageFilter.apply(structure.blocks(), imageOptions(run), url -> url);
    String text = BlockPacker.body(images.blocks());
    if (text.length() < 100 && scriptCount > 3
        && config.reliability().renderMode() == CrawlConfiguration.RenderMode.AUTO
        && !browserRendered(acquisition)) {
      queue.publish(PipelineMessage.create(run.getCrateId(), WorkStage.BROWSER_FETCH,
          IngestionService.payload(run.getCrateId(), run.getId(), acquisition.getSourceItemId()),
          run.getId(), run.getCrateId() + ":browser:" + acquisition.getSourceItemId(), 80));
      return;
    }
    String sourceUri = canonical(page, acquisition);
    Packed packed = pack(run, images.blocks(), config.output());
    Map<String, Object> pageMeta = new LinkedHashMap<>();
    pageMeta.put("openGraph", extractOpenGraph(page));
    pageMeta.put("headings", page.select("h1,h2,h3").eachText());
    pageMeta.put("acquisitionStatus", acquisition.getStatusCode());
    packed.describe(pageMeta);
    persist(run, acquisition, sourceUri, blankToNull(page.title()),
        blankToNull(page.selectFirst("html") == null ? null : page.selectFirst("html").attr("lang")),
        meta(page, "meta[name=description]", "content"),
        meta(page, "meta[name=author]", "content"), text, mapper.writeValueAsString(pageMeta),
        packed.drafts(), config.output(), images, true, packed.fingerprint());
    discover(run, acquisition, page, config);
  }

  private void parseText(IngestionRun run, AcquisitionRecord acquisition, byte[] raw, Files files)
      throws Exception {
    String path = acquisition.getRequestedLocator();
    String value = new String(raw, StandardCharsets.UTF_8);
    value = java.text.Normalizer.normalize(value.replace("\r\n", "\n").replace('\r', '\n'),
        java.text.Normalizer.Form.NFC);
    String lowerType = acquisition.getContentType() == null ? ""
        : acquisition.getContentType().toLowerCase(Locale.ROOT);
    String lowerPath = path == null ? "" : path.toLowerCase(Locale.ROOT);
    boolean markdown = lowerType.contains("markdown") || lowerPath.endsWith(".md")
        || lowerPath.endsWith(".markdown");
    String codeLanguage = markdown ? null : LanguageRegistry.languageOf(path);
    ChunkOptions options = options(run, files.output());

    String format;
    String body;
    String title = null;
    List<String> headings = List.of();
    List<ChunkDraft> drafts;
    Packed packed = null;
    ImageFilter.Outcome imageOutcome = null;
    if (lowerType.startsWith("image/")) {
      parseImageFile(run, acquisition, path, files);
      return;
    }
    if (markdown) {
      format = "markdown";
      var structure = MarkdownBlocks.parse(value);
      headings = structure.headings();
      imageOutcome = ImageFilter.apply(structure.blocks(), imageOptions(run),
          url -> repoImageUrl(acquisition.getFinalLocator(), path, url));
      body = BlockPacker.body(imageOutcome.blocks());
      title = headings.isEmpty() ? null : headings.get(0);
      packed = pack(run, imageOutcome.blocks(), files.output());
      drafts = packed.drafts();
    } else if (codeLanguage != null) {
      format = "code";
      body = value.stripTrailing();
      drafts = CodeChunker.chunk(path, body, options);
    } else {
      format = "text";
      List<Block> blocks = new ArrayList<>();
      for (String paragraph : normalizeBlock(value).split("\n{2,}"))
        if (!paragraph.isBlank()) blocks.add(Block.prose(List.of(), paragraph.strip()));
      body = BlockPacker.body(blocks);
      packed = pack(run, blocks, files.output());
      drafts = packed.drafts();
    }
    if (body.isBlank()) return;
    if (title == null) title = filename(path);
    Map<String, Object> meta = new LinkedHashMap<>(files.origin());
    meta.put("path", path);
    meta.put("format", format);
    if (codeLanguage != null) meta.put("language", codeLanguage);
    meta.put("headings", headings);
    if (packed != null) packed.describe(meta);
    persist(run, acquisition, acquisition.getFinalLocator(), title, null, null, null, body,
        mapper.writeValueAsString(meta), drafts, files.output(), imageOutcome, false,
        packed == null ? "" : packed.fingerprint());
  }

  private ImageFilter.Options imageOptions(IngestionRun run) {
    if (ragSettings == null) return ImageFilter.Options.disabled();
    var settings = ragSettings.current(run.getCrateId());
    return ImageFilter.Options.of(settings.isImageIndexingEnabled(), settings.getImageMinSize(),
        settings.getImageSkipPatterns());
  }

  /** A repository-relative image path in Markdown becomes the link to that file on the forge. */
  private static String repoImageUrl(String sourceUri, String documentPath, String url) {
    if (url == null || url.isBlank()) return null;
    String lower = url.toLowerCase(Locale.ROOT);
    if (lower.startsWith("http://") || lower.startsWith("https://")) return url;
    if (lower.startsWith("data:") || lower.startsWith("//") || lower.contains(":")) return null;
    var m = java.util.regex.Pattern.compile("^(git\\+.+@[0-9a-fA-F]{40}/)(.+)$").matcher(sourceUri == null ? "" : sourceUri);
    if (!m.matches()) return null;
    String cleaned = url.contains("#") ? url.substring(0, url.indexOf('#')) : url;
    cleaned = cleaned.contains("?") ? cleaned.substring(0, cleaned.indexOf('?')) : cleaned;
    java.net.URI base = java.net.URI.create("file:///" + (cleaned.startsWith("/") ? "" : (documentPath == null ? "" : documentPath.replace(" ", "%20"))));
    String resolved;
    try {
      resolved = cleaned.startsWith("/") ? cleaned.substring(1)
          : base.resolve(cleaned.replace(" ", "%20")).getPath().replaceFirst("^/+", "");
    } catch (RuntimeException e) {
      return null;
    }
    return tech.wenisch.contextcrate.util.GitWebLinks.viewUrl(m.group(1) + resolved);
  }

  /** A standalone image file in a repository: findable by name and, optionally, by description. */
  private void parseImageFile(IngestionRun run, AcquisitionRecord acquisition, String path,
      Files files) throws Exception {
    ImageFilter.Options options = imageOptions(run);
    if (!options.enabled()) return;
    String name = filename(path);
    ImageRef ref = new ImageRef(path, null, null, null, null, null, "", false);
    String link = tech.wenisch.contextcrate.util.GitWebLinks.viewUrl(acquisition.getFinalLocator());
    String body = "Image file " + name + "\nPath: " + path + "\nImage: " + ref.label();
    String reason = ImageFilter.reject(ref, options);
    Map<String, Object> meta = new LinkedHashMap<>();
    meta.put("connector", files.origin().get("connector"));
    meta.put("path", path);
    meta.put("format", "image");
    List<ChunkDraft> drafts = reason != null ? List.of()
        : List.of(new ChunkDraft(name, body, "image", null, null, null, null));
    ImageFilter.Outcome outcome = new ImageFilter.Outcome(List.of(),
        reason == null ? List.of(ref) : List.of(),
        reason == null ? List.of() : List.of(new ImageFilter.Skipped(ref, reason)));
    persist(run, acquisition, acquisition.getFinalLocator(), name, null, null, null, body,
        mapper.writeValueAsString(meta), drafts, files.output(), outcome, false, "");
  }

  /** Chunks of a document plus how they were made (empty fingerprint = standard chunking). */
  private record Packed(List<ChunkDraft> drafts, String fingerprint, SemanticChunker.Stats stats,
      CrawlConfiguration.SemanticChunking config) {
    void describe(Map<String, Object> meta) {
      if (!fingerprint.isEmpty()) meta.put("chunking", fingerprint);
      if (stats == null) return;
      Map<String, Object> semantic = new LinkedHashMap<>();
      semantic.put("applied", stats.applied());
      semantic.put("method", config.describe());
      semantic.put("sentences", stats.sentences());
      semantic.put("breakpoints", stats.breakpoints());
      semantic.put("threshold", Math.round(stats.threshold() * 10_000d) / 10_000d);
      if (stats.fallback() != null) semantic.put("fallback", stats.fallback());
      meta.put("semantic", semantic);
    }
  }

  /** Standard packing, or semantic chunking when the job asks for it (fail-open to standard). */
  private Packed pack(IngestionRun run, List<Block> blocks, CrawlConfiguration.Output output) {
    ChunkOptions options = options(run, output);
    var semantic = output.semantic();
    if (!semantic.enabled()) return new Packed(BlockPacker.pack(blocks, options), "", null, semantic);
    var embedding = providers.effectiveEmbedding(run.getCrateId());
    boolean embeddingsAvailable;
    try (var ignored = tech.wenisch.contextcrate.config.CrateContext.use(run.getCrateId())) {
      embeddingsAvailable = embeddings != null && embeddings.available();
    }
    String fingerprint = "semantic:" + semantic.describe() + ":" + semantic.minChars() + ":"
        + options.size() + ":" + options.overlap() + ":" + embedding.provider() + ":"
        + embedding.localModelId() + ":" + embedding.openaiModel();
    if (!embeddingsAvailable) {
      cm.count("ingestion.semantic.fallback", run.getCrateId(), "reason", "unavailable");
      return new Packed(BlockPacker.pack(blocks, options), "semantic-fallback",
          SemanticChunker.Stats.fallback("unavailable", 0), semantic);
    }
    long started = System.nanoTime();
    SemanticChunker.Result result;
    try (var ignored = tech.wenisch.contextcrate.config.CrateContext.use(run.getCrateId())) {
      result = SemanticChunker.pack(blocks, options, semantic,
          texts -> limiter.call(run.getCrateId(), () -> embeddings.embedDocuments(texts)));
    } finally {
      cm.time("ingestion.semantic.duration", run.getCrateId(), System.nanoTime() - started);
    }
    var stats = result.stats();
    if (stats.applied()) {
      cm.summary("ingestion.semantic.sentences", run.getCrateId(), stats.sentences());
      cm.summary("ingestion.semantic.breakpoints", run.getCrateId(), stats.breakpoints());
      cm.summary("ingestion.semantic.threshold", run.getCrateId(), stats.threshold());
      return new Packed(result.drafts(), fingerprint, stats, semantic);
    }
    cm.count("ingestion.semantic.fallback", run.getCrateId(), "reason", stats.fallback());
    // A failure may be temporary, so the next run tries again; other reasons depend only on the content.
    return new Packed(result.drafts(), "error".equals(stats.fallback()) ? "semantic-fallback" : fingerprint,
        stats, semantic);
  }

  private String storedChunking(NormalizedDocument document) {
    try {
      return mapper.readTree(document.getMetadataJson()).path("chunking").asText("");
    } catch (Exception e) {
      return "";
    }
  }

  private ChunkOptions options(IngestionRun run, CrawlConfiguration.Output output) {
    int size = effectiveChunkSize(run, output.chunkSize());
    return new ChunkOptions(size, Math.min(output.chunkOverlap(), Math.max(0, size - 1)));
  }

  private void persist(IngestionRun run, AcquisitionRecord acquisition, String sourceUri,
      String title, String language, String description, String author, String body,
      String metadata, List<ChunkDraft> drafts, CrawlConfiguration.Output output,
      ImageFilter.Outcome images, boolean describable, String chunking) {
    String hash = Hashing.sha256(body);
    String identityUri = ingestion.connector(run) == ConnectorType.GIT
        ? acquisition.getRequestedLocator() : sourceUri;
    var current = documents.findTopByCrateIdAndSourceIdAndIdentityUriOrderByVersionNumberDesc(
        run.getCrateId(), run.getSourceId(), identityUri);
    // A removed object that returns is new again, even with the same content.
    if (current.filter(document -> document.isCurrentVersion() && document.getContentHash().equals(hash)
        && chunking.equals(storedChunking(document))).isPresent()) {
      cm.count("ingestion.documents", run.getCrateId(), "result", "unchanged");
      return;
    }
    // New versions of a document always fit. Documents parsed at the same moment may exceed the limit by a few.
    if (permissions != null && current.filter(NormalizedDocument::isCurrentVersion).isEmpty()) {
      var allowed = permissions.forCrate(run.getCrateId());
      if (allowed.limit(tech.wenisch.contextcrate.role.Limit.DOCUMENTS) > 0) try {
        allowed.requireRoom(tech.wenisch.contextcrate.role.Limit.DOCUMENTS, documents.countByCrateIdAndCurrentVersionTrue(run.getCrateId()));
      } catch (tech.wenisch.contextcrate.role.LimitExceededException refused) {
        acquisition.failure(FetchOutcome.BLOCKED, refused.getMessage());
        cm.count("ingestion.documents", run.getCrateId(), "result", "refused");
        return;
      }
    }
    UUID documentId = stable("document:" + run.getId() + ":" + sourceUri);
    NormalizedDocument value = new NormalizedDocument(documentId, run.getId(),
        acquisition.getId(), sourceUri, title, language, description, author, body,
        hash, metadata);
    value.assignCrate(run.getCrateId());
    value.version(run.getSourceId(), identityUri,
        current.map(document -> document.getVersionNumber() + 1).orElse(1));
    current.ifPresent(document -> { document.supersede(); documents.save(document); });
    NormalizedDocument document = documents.save(value);
    var produced = toChunks(document, drafts);
    recordImages(run, acquisition, document, images, describable);
    chunks.saveAll(produced);
    cm.count("ingestion.documents", run.getCrateId(), "result", current.isPresent() ? "updated" : "new");
    cm.summary("ingestion.chunks_per_document", run.getCrateId(), produced.size());
    cm.summary("ingestion.document_characters", run.getCrateId(), body.length());
    extraction.publish(document, false);
    queue.publish(PipelineMessage.create(run.getCrateId(), WorkStage.INDEX,
        IngestionService.payload(run.getCrateId(), run.getId(), document.getId()), run.getId(),
        run.getCrateId() + ":index:" + document.getId(), 20));
  }

  private void recordImages(IngestionRun run, AcquisitionRecord acquisition, NormalizedDocument document,
      ImageFilter.Outcome outcome, boolean describable) {
    if (outcome == null || imageRows == null || ragSettings == null) return;
    var settings = ragSettings.current(run.getCrateId());
    if (!settings.isImageIndexingEnabled()) return;
    boolean describe = settings.isImageDescriptionEnabled() && providers.allowVisionDescriptions(run.getCrateId());
    long alreadyQueued = imageRows.countByRunId(run.getId());
    boolean gitImageFile = acquisition.getContentType() != null && acquisition.getContentType().startsWith("image/");
    for (ImageRef ref : outcome.kept()) {
      DocumentImage row = new DocumentImage(run.getCrateId(), document.getId(), run.getId(),
          ref.url() == null ? "inline-svg" : ref.url(),
          gitImageFile ? tech.wenisch.contextcrate.util.GitWebLinks.viewUrl(acquisition.getFinalLocator()) : null,
          ref.alt(), ref.caption(), null, null);
      boolean canDescribe = describe && ref.url() != null && (describable || gitImageFile)
          && alreadyQueued < settings.getImageMaxPerRun();
      if (canDescribe) {
        row.queue(gitImageFile ? acquisition.getArtifactKey() : null);
        imageRows.save(row);
        alreadyQueued++;
        queue.publish(PipelineMessage.create(run.getCrateId(), WorkStage.IMAGE_DESCRIBE,
            IngestionService.payload(run.getCrateId(), run.getId(), row.getId()), run.getId(),
            run.getCrateId() + ":image:" + row.getId(), 5));
      } else {
        imageRows.save(row);
      }
      cm.count("images", run.getCrateId(), "result", "kept");
    }
    int skippedRows = 0;
    for (ImageFilter.Skipped skipped : outcome.skipped()) {
      cm.count("images", run.getCrateId(), "result", "skipped");
      if (skippedRows++ >= 50) continue;
      DocumentImage row = new DocumentImage(run.getCrateId(), document.getId(), run.getId(),
          skipped.image().url() == null ? "inline-svg" : skipped.image().url(), null,
          skipped.image().alt(), skipped.image().caption(), null, null);
      row.skip(skipped.reason());
      imageRows.save(row);
    }
  }

  private void discover(IngestionRun run, AcquisitionRecord acquisition,
      org.jsoup.nodes.Document page, CrawlConfiguration config) {
    int depth = items.findById(acquisition.getSourceItemId()).map(SourceItem::getDepth).orElse(0);
    if (depth >= config.scope().maxDepth()) return;
    for (Element link : page.select("a[href]")) {
      if (items.countByRunId(run.getId()) >= config.scope().maxPages()) break;
      String raw = link.absUrl("href");
      if (raw.isBlank() || !urls.inScope(raw, config.scope())) continue;
      String canonical;
      try {
        canonical = urls.canonicalize(raw);
      } catch (IllegalArgumentException e) {
        continue;
      }
      if (items.findByRunIdAndSourceUri(run.getId(), canonical).isPresent()) continue;
      try {
        SourceItem item = new SourceItem(UUID.randomUUID(), run.getId(), raw, canonical, depth + 1);
        item.assignCrate(run.getCrateId());
        item.status(FrontierStatus.QUEUED);
        items.save(item);
        queue.publish(PipelineMessage.create(run.getCrateId(), WorkStage.WEB_FETCH,
            IngestionService.payload(run.getCrateId(), run.getId(), item.getId()), run.getId(),
            run.getCrateId() + ":web-fetch:" + item.getId(), 10));
      } catch (DataIntegrityViolationException ignored) {
      }
    }
  }

  private static List<DocumentChunk> toChunks(NormalizedDocument document, List<ChunkDraft> drafts) {
    List<DocumentChunk> result = new ArrayList<>();
    int ordinal = 0;
    for (ChunkDraft draft : drafts) {
      String content = draft.content().strip();
      if (content.isBlank()) continue;
      // Code keeps its indentation, so only blank lines around it are removed.
      if (ChunkDraft.CODE.equals(draft.kind())) content = draft.content().stripTrailing();
      DocumentChunk chunk = new DocumentChunk(
          stable("chunk:" + document.getId() + ":" + ordinal), document.getId(), ordinal++,
          draft.heading(), content, Hashing.sha256(content));
      chunk.assignCrate(document.getCrateId());
      chunk.describe(draft.kind(), draft.language(), draft.symbol(), draft.startLine(),
          draft.endLine());
      // The overlap is only kept when it provably is the end of the previous chunk after stripping.
      int overlap = draft.overlap();
      String before = result.isEmpty() ? null : result.get(result.size() - 1).getContent();
      if (before == null) overlap = 0;
      else if (overlap > 0 && (overlap > content.length() || !before.endsWith(content.substring(0, overlap)))) overlap = 0;
      else if (overlap < 0) overlap = TextSplitter.CONTINUES;
      chunk.overlap(overlap);
      result.add(chunk);
    }
    return result;
  }
  private int effectiveChunkSize(IngestionRun run, int configuredSize) {
    var embedding = providers.effectiveEmbedding(run.getCrateId());
    if (!"openai-compatible".equals(embedding.provider())) return configuredSize;
    return Math.min(configuredSize, embedding.openaiMaxInputCharacters());
  }

  private static Element preferredRoot(org.jsoup.nodes.Document page) {
    Element value = page.selectFirst("main,article,[role=main]");
    return value == null ? page.body() : value;
  }
  private static String canonical(org.jsoup.nodes.Document page, AcquisitionRecord acquisition) {
    Element link = page.selectFirst("link[rel=canonical][href]");
    String raw = link == null ? acquisition.getFinalLocator() : link.absUrl("href");
    return raw == null || raw.isBlank() ? acquisition.getRequestedLocator() : raw;
  }
  private static boolean browserRendered(AcquisitionRecord acquisition) {
    return acquisition.getArtifactKey() != null
        && acquisition.getArtifactKey().endsWith(".rendered.html");
  }
  private static String normalizeInline(String value) {
    return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC)
        .replaceAll("\\s+", " ").trim();
  }
  private static String normalizeBlock(String value) {
    return Arrays.stream(value.split("\n", -1))
        .map(String::stripTrailing)
        .reduce((left, right) -> left + "\n" + right).orElse("")
        .replaceAll("\n{3,}", "\n\n").trim();
  }
  private static String meta(org.jsoup.nodes.Document page, String selector, String attribute) {
    Element element = page.selectFirst(selector);
    return blankToNull(element == null ? null : element.attr(attribute));
  }
  private static Map<String, String> extractOpenGraph(org.jsoup.nodes.Document page) {
    Map<String, String> result = new LinkedHashMap<>();
    for (Element element : page.select("meta[property^=og:]"))
      result.put(element.attr("property"), element.attr("content"));
    return result;
  }
  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }
  private static String filename(String path) {
    int slash = path == null ? -1 : path.lastIndexOf('/');
    return path == null ? "Document" : path.substring(slash + 1);
  }
  private static UUID stable(String value) {
    return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
  }
}
