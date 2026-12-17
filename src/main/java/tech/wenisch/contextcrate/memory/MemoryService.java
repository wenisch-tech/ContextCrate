package tech.wenisch.contextcrate.memory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.config.CrateContext;
import tech.wenisch.contextcrate.embedding.EmbeddingProvider;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.domain.PipelineTypes.FrontierStatus;
import tech.wenisch.contextcrate.domain.PipelineTypes.RunStatus;
import tech.wenisch.contextcrate.domain.PipelineTypes.WorkStage;
import tech.wenisch.contextcrate.index.SearchIndex;
import tech.wenisch.contextcrate.metrics.CrateMetrics;
import tech.wenisch.contextcrate.queue.PipelineMessage;
import tech.wenisch.contextcrate.queue.PipelineQueue;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.security.ApiKeyPrincipal;
import tech.wenisch.contextcrate.service.CrateAccessService;
import tech.wenisch.contextcrate.service.IngestionService;
import tech.wenisch.contextcrate.service.chunking.TextSplitter;
import tech.wenisch.contextcrate.storage.Hashing;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The memory of a {@link Crate.Kind#MEMORY} crate: every entry is one {@link NormalizedDocument} whose body is the
 * exact text received. Chunks and index records derive from it, so they can be rebuilt from the raw log at any time.
 */
@Service
public class MemoryService {
  private static final Logger log = LoggerFactory.getLogger(MemoryService.class);
  private static final String URI_PREFIX = "memory://";
  static final int CHUNK_CHARACTERS = 1_500;
  static final int CHUNK_OVERLAP = 200;
  static final int MAX_METADATA_CHARACTERS = 200;
  static final int MAX_TAGS = 20;
  /** Above crawl indexing, so that a waiting store call is not stuck behind a large ingestion run. */
  private static final int INDEX_PRIORITY = 100;
  private static final long POLL_MS = 100;
  /** The most entries that recall in full mode reads. */
  static final int FULL_FETCH_CAP = 1_000;

  /** @param clientTimestamp the client's own time of the entry, kept as metadata */
  public record StoreRequest(String content, String sessionId, String role, List<String> tags, String idempotencyKey,
      String clientTimestamp) {
    public StoreRequest(String content) {
      this(content, null, null, null, null, null);
    }
    public StoreRequest {
      tags = tags == null ? List.of() : List.copyOf(tags);
    }
  }

  /** @param indexed false when the wait for indexing ran out; the entry becomes searchable shortly */
  public record StoreResult(UUID id, Instant createdAt, boolean indexed) {}

  public record Entry(UUID id, Instant createdAt, String content, String sessionId, String role, List<String> tags,
      String clientTimestamp, String writtenBy) {}

  public record Page(long total, List<Entry> entries) {}

  /** @param passage the matching chunk, verbatim */
  public record Match(Entry entry, String passage, float score) {}

  private final CrateRepository crates;
  private final CrateAccessService access;
  private final SourceRepository sources;
  private final IngestionJobRepository jobs;
  private final IngestionRunRepository runs;
  private final SourceItemRepository items;
  private final AcquisitionRecordRepository acquisitions;
  private final NormalizedDocumentRepository documents;
  private final DocumentChunkRepository chunks;
  private final AuditLogRepository audits;
  private final PipelineQueue queue;
  private final SearchIndex index;
  private final RagSettingsService settings;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transaction;
  private final EmbeddingProvider embeddings;
  private final Map<String, MemoryWriteStrategy> strategies;
  private final int maxEntryCharacters;
  private final long storeWaitMs;
  private final JsonMapper mapper = JsonMapper.builder().build();
  private CrateMetrics metrics = CrateMetrics.noop();

  public MemoryService(CrateRepository crates, CrateAccessService access, SourceRepository sources,
      IngestionJobRepository jobs, IngestionRunRepository runs, SourceItemRepository items,
      AcquisitionRecordRepository acquisitions, NormalizedDocumentRepository documents, DocumentChunkRepository chunks,
      AuditLogRepository audits, PipelineQueue queue, SearchIndex index, RagSettingsService settings, JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager, List<MemoryWriteStrategy> strategies, EmbeddingProvider embeddings,
      @Value("${contextcrate.memory.max-entry-characters:64000}") int maxEntryCharacters,
      @Value("${contextcrate.memory.store-wait-ms:10000}") long storeWaitMs) {
    this.crates = crates; this.access = access; this.sources = sources; this.jobs = jobs; this.runs = runs;
    this.items = items; this.acquisitions = acquisitions; this.documents = documents; this.chunks = chunks;
    this.audits = audits; this.queue = queue; this.index = index; this.settings = settings; this.jdbc = jdbc;
    this.embeddings = embeddings;
    this.transaction = new TransactionTemplate(transactionManager);
    this.strategies = strategies.stream().collect(Collectors.toMap(MemoryWriteStrategy::name, Function.identity()));
    this.maxEntryCharacters = maxEntryCharacters;
    this.storeWaitMs = storeWaitMs;
  }

  @Autowired(required = false)
  public void setMetrics(CrateMetrics metrics) {
    this.metrics = metrics;
  }

  // Deliberately not transactional: the rows must be committed before indexing can see them, and waiting for the
  // index must not hold a database connection.
  public StoreResult store(UUID crateId, StoreRequest request) {
    requireMemory(crateId, CrateMember.Role.EDITOR);
    validate(request);
    long started = System.nanoTime();
    var strategyName = settings.current(crateId).getMemoryStrategy();
    var strategy = strategies.get(strategyName);
    if (strategy == null) throw new IllegalStateException("Unknown memory strategy " + strategyName);
    var records = strategy.records(request);
    StoreResult result = null;
    for (int i = 0; i < records.size(); i++) {
      var record = records.get(i);
      UUID id = record.idempotencyKey() == null || record.idempotencyKey().isBlank() ? UUID.randomUUID()
          : stable("memory:" + crateId + ":" + i + ":" + record.idempotencyKey());
      StoreResult saved = save(crateId, id, record);
      if (result == null) result = saved;
    }
    metrics.time("memory.store.duration", crateId, System.nanoTime() - started);
    return result;
  }

  private StoreResult save(UUID crateId, UUID id, StoreRequest record) {
    Written written;
    try {
      written = transaction.execute(status -> write(crateId, id, record));
    } catch (DataIntegrityViolationException race) {
      // Another call created the same entry, or the crate's first provenance rows, at the same moment.
      written = transaction.execute(status -> write(crateId, id, record));
    }
    if (written.runId() != null)
      queue.publish(PipelineMessage.create(crateId, WorkStage.INDEX,
          IngestionService.payload(crateId, written.runId(), id), written.runId(),
          crateId + ":memory-index:" + written.runId(), INDEX_PRIORITY));
    boolean indexed = awaitIndexed(id);
    if (!indexed) metrics.count("memory.store.wait_timeouts", crateId);
    return new StoreResult(id, written.createdAt(), indexed);
  }

  /** @param runId the run that has to be indexed, or null when the entry existed already */
  private record Written(Instant createdAt, UUID runId) {}

  private Written write(UUID crateId, UUID id, StoreRequest request) {
    var existing = documents.findByIdAndCrateId(id, crateId).orElse(null);
    if (existing != null) return new Written(existing.getCreatedAt(), null);

    Source source = sources.findByCrateId(crateId).stream().filter(s -> s.getConnectorType() == ConnectorType.MEMORY)
        .findFirst().orElseGet(() -> sources.save(new Source(stable("memory-source:" + crateId), crateId,
            "Agent memory", "Entries stored by agents", ConnectorType.MEMORY, "{}")));
    IngestionJob job = jobs.findBySourceIdOrderByCreatedAtDesc(source.getId()).stream().findFirst()
        .orElseGet(() -> jobs.save(new IngestionJob(stable("memory-job:" + crateId), crateId, source.getId(), "Memory", "{}")));
    IngestionRun run = new IngestionRun(UUID.randomUUID(), crateId, source.getId(), job.getId(), "{}", "{}");
    run.status(RunStatus.COMPLETED);
    runs.save(run);

    String content = request.content();
    String uri = URI_PREFIX + id;
    String hash = Hashing.sha256(content);
    SourceItem item = new SourceItem(UUID.randomUUID(), run.getId(), uri, uri, 0);
    item.assignCrate(crateId);
    item.status(FrontierStatus.FETCHED);
    items.save(item);
    AcquisitionRecord acquisition = new AcquisitionRecord(UUID.randomUUID(), run.getId(), item.getId(), uri);
    acquisition.assignCrate(crateId);
    acquisition.success(uri, 200, "text/plain", "UTF-8", null, hash, content.getBytes(StandardCharsets.UTF_8).length, 0);
    acquisitions.save(acquisition);

    String title = title(content);
    var document = new NormalizedDocument(id, run.getId(), acquisition.getId(), uri, title, null, null, "Agent memory",
        content, hash, metadata(id, request));
    document.assignCrate(crateId);
    // The database keeps microseconds; store must report the same time as later reads.
    document.createdAt(java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    document.version(source.getId(), uri, 1);
    documents.save(document);
    saveChunks(crateId, id, title, content);
    return new Written(document.getCreatedAt(), run.getId());
  }

  private void saveChunks(UUID crateId, UUID documentId, String title, String content) {
    var parts = content.length() <= CHUNK_CHARACTERS
        ? List.of(new TextSplitter.Part(content, 0))
        : TextSplitter.proseParts(content, CHUNK_CHARACTERS, CHUNK_OVERLAP);
    int ordinal = 0;
    for (var part : parts) {
      var chunk = new DocumentChunk(stable("chunk:" + documentId + ":" + ordinal), documentId, ordinal++, title,
          part.text(), Hashing.sha256(part.text()));
      chunk.assignCrate(crateId);
      chunk.overlap(part.overlap());
      chunks.save(chunk);
    }
  }

  private boolean awaitIndexed(UUID id) {
    long deadline = System.nanoTime() + storeWaitMs * 1_000_000;
    while (!documents.existsByIdAndIndexedTrue(id)) {
      if (System.nanoTime() >= deadline) return false;
      try {
        Thread.sleep(POLL_MS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return true;
  }

  public Entry get(UUID crateId, UUID id) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    return documents.findByIdAndCrateId(id, crateId).filter(MemoryService::isEntry).map(this::entry)
        .orElseThrow(() -> unknown(id));
  }

  /** Time-ordered browsing straight from the database, with the true total. */
  public Page list(UUID crateId, int limit, int offset, boolean newestFirst) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    String where = " from normalized_document where crate_id = ? and current_version and identity_uri like 'memory://%'";
    long total = jdbc.queryForObject("select count(*)" + where, Long.class, crateId);
    List<UUID> ids = jdbc.queryForList("select id" + where + " order by created_at " + (newestFirst ? "desc" : "asc")
        + ", id limit ? offset ?", UUID.class, crateId, limit, Math.max(0, offset));
    var found = byId(ids);
    return new Page(total, ids.stream().map(found::get).filter(java.util.Objects::nonNull).map(this::entry).toList());
  }

  /**
   * Hybrid search over the entries. The matching chunks of one entry collapse into one result, ranked by the best.
   *
   * @param mode lexical, semantic, hybrid or fusion; null means the crate's configured mode
   */
  public List<Match> recall(UUID crateId, String query, int limit, String mode)
      throws IOException, InterruptedException {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    var configured = settings.current(crateId);
    if (!"smart".equals(configured.getMemoryMode())) {
      int count = "last-k".equals(configured.getMemoryMode()) ? configured.getMemoryLastK() : FULL_FETCH_CAP;
      return newest(crateId, count);
    }
    if (query == null || query.isBlank()) throw new IllegalArgumentException("query is required");
    var hits = index.search(new SearchIndex.SearchRequest(crateId, query, Math.min(limit * 3, 100), null, "chunk",
        mode == null || mode.isBlank() ? configuredMode(crateId) : mode)).hits();
    var best = new LinkedHashMap<UUID, SearchIndex.SearchHit>();
    for (var hit : hits) best.putIfAbsent(hit.documentId(), hit);
    var found = byId(new ArrayList<>(best.keySet()));
    return best.values().stream()
        // A hit without a row is an entry that was forgotten while the index still held it.
        .filter(hit -> found.containsKey(hit.documentId()) && isEntry(found.get(hit.documentId()))
            && found.get(hit.documentId()).getCrateId().equals(crateId))
        .limit(limit)
        .map(hit -> new Match(entry(found.get(hit.documentId())),
            hit.content() == null ? hit.snippet() : hit.content(), hit.score()))
        .toList();
  }

  /** @return smart, last-k or full: what {@link #recall} returns for this crate */
  public String recallMode(UUID crateId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    return settings.current(crateId).getMemoryMode();
  }

  /** The newest entries, newest first; the caller decides how many fit and in which order to show them. */
  private List<Match> newest(UUID crateId, int count) {
    return list(crateId, count, 0, true).entries().stream().map(entry -> new Match(entry, entry.content(), 0f)).toList();
  }

  private String configuredMode(UUID crateId) {
    try (var ignored = CrateContext.use(crateId)) {
      return embeddings.available() ? settings.current(crateId).getRetrievalMode() : "lexical";
    }
  }

  /**
   * Hard-deletes an entry. The rows go first and the index second, so that an indexer running at the same time
   * finds no row and removes what it wrote. The index is cleared even without a row, which makes a retry after an
   * index failure effective.
   */
  public void forget(UUID crateId, UUID id) throws IOException, InterruptedException {
    requireMemory(crateId, CrateMember.Role.EDITOR);
    boolean deleted = Boolean.TRUE.equals(transaction.execute(status -> {
      var document = documents.findByIdAndCrateId(id, crateId).filter(MemoryService::isEntry).orElse(null);
      if (document == null) return false;
      chunks.deleteByDocumentId(id);
      documents.delete(document);
      audits.save(new AuditLog(crateId, actor(), "MEMORY_FORGET", id.toString(), "Memory entry deleted"));
      return true;
    }));
    index.delete(crateId, id);
    if (!deleted) throw unknown(id);
    metrics.count("memory.forget.count", crateId);
    log.info("Memory entry forgotten: crate={}, entry={}", crateId, id);
  }

  private void requireMemory(UUID crateId, CrateMember.Role role) {
    if (role == CrateMember.Role.VIEWER) access.require(crateId, role);
    else access.requireMutable(crateId, role);
    var crate = crates.findById(crateId).orElseThrow();
    crate.requireMemory();
    crate.requireActive();
  }

  private void validate(StoreRequest request) {
    String content = request.content();
    if (content == null || content.isBlank()) throw new IllegalArgumentException("content is required");
    if (content.length() > maxEntryCharacters)
      throw new IllegalArgumentException("content has " + content.length() + " characters; the maximum is " + maxEntryCharacters);
    if (content.indexOf('\0') >= 0) throw new IllegalArgumentException("content must not contain NUL characters");
    if (request.tags().size() > MAX_TAGS) throw new IllegalArgumentException("at most " + MAX_TAGS + " tags are allowed");
    bounded("sessionId", request.sessionId());
    bounded("role", request.role());
    bounded("timestamp", request.clientTimestamp());
    request.tags().forEach(tag -> bounded("tag", tag));
  }

  private static void bounded(String field, String value) {
    if (value != null && value.length() > MAX_METADATA_CHARACTERS)
      throw new IllegalArgumentException(field + " is longer than " + MAX_METADATA_CHARACTERS + " characters");
  }

  private Map<UUID, NormalizedDocument> byId(List<UUID> ids) {
    return documents.findAllById(ids).stream().collect(Collectors.toMap(NormalizedDocument::getId, Function.identity()));
  }

  private String metadata(UUID id, StoreRequest request) {
    Map<String, Object> value = new LinkedHashMap<>();
    value.put("kind", "memory");
    value.put("entryId", id.toString());
    value.put("sessionId", request.sessionId());
    value.put("role", request.role());
    value.put("tags", request.tags());
    value.put("clientTimestamp", request.clientTimestamp());
    value.put("writtenBy", actor());
    return mapper.writeValueAsString(value);
  }

  private Entry entry(NormalizedDocument document) {
    JsonNode metadata = mapper.readTree(document.getMetadataJson());
    List<String> tags = new ArrayList<>();
    metadata.path("tags").forEach(tag -> tags.add(tag.asString()));
    return new Entry(document.getId(), document.getCreatedAt(), document.getBody(), text(metadata, "sessionId"),
        text(metadata, "role"), tags, text(metadata, "clientTimestamp"), text(metadata, "writtenBy"));
  }

  private static String text(JsonNode node, String field) {
    return node.hasNonNull(field) ? node.get(field).asString() : null;
  }

  private static boolean isEntry(NormalizedDocument document) {
    return document.getIdentityUri().startsWith(URI_PREFIX);
  }

  private static NoSuchElementException unknown(UUID id) {
    return new NoSuchElementException("No memory entry " + id + " exists in this crate.");
  }

  private static String title(String content) {
    String line = content.strip().lines().findFirst().orElse("").strip();
    return line.length() > 80 ? line.substring(0, 80) : line;
  }

  private static UUID stable(String name) {
    return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
  }

  private static String actor() {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null) return "system";
    return authentication.getPrincipal() instanceof ApiKeyPrincipal key ? key.name() : authentication.getName();
  }
}
