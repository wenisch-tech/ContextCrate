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
  private final TokenCounter tokens;
  private final EntityResolutionService entities;
  private final MemoryFactService facts;
  private final MemoryExtractionService extraction;
  private final MemoryStructureService structure;
  private final MemoryRecordFinder finder;
  private final PredicateResolutionService predicates;
  private final MemoryGraphService graph;

  /** @param clientTimestamp the client's own time of the entry, kept as metadata */
  public record StoreRequest(String content, String sessionId, String role, List<String> tags, String idempotencyKey,
      String clientTimestamp, List<EntityResolutionService.EntityInput> entities,
      List<MemoryExtractionService.FactInput> facts) {
    public StoreRequest(String content, String sessionId, String role, List<String> tags, String idempotencyKey,
        String clientTimestamp, List<EntityResolutionService.EntityInput> entities) {
      this(content, sessionId, role, tags, idempotencyKey, clientTimestamp, entities, List.of());
    }
    public StoreRequest(String content, String sessionId, String role, List<String> tags, String idempotencyKey,
        String clientTimestamp) {
      this(content, sessionId, role, tags, idempotencyKey, clientTimestamp, List.of(), List.of());
    }
    public StoreRequest(String content) {
      this(content, null, null, null, null, null);
    }
    public StoreRequest {
      tags = tags == null ? List.of() : List.copyOf(tags);
      entities = entities == null ? List.of() : List.copyOf(entities);
      facts = facts == null ? List.of() : List.copyOf(facts);
    }
  }

  /** @param indexed false while the entry is still being indexed; it becomes searchable shortly */
  public record StoreResult(UUID id, Instant createdAt, boolean indexed, String sessionId, boolean sessionCreated,
      List<EntityResolutionService.Resolved> entities, List<MemoryFactService.Conflict> conflicts) {
    public StoreResult(UUID id, Instant createdAt, boolean indexed, String sessionId, boolean sessionCreated,
        List<EntityResolutionService.Resolved> entities) {
      this(id, createdAt, indexed, sessionId, sessionCreated, entities, List.of());
    }
    public StoreResult(UUID id, Instant createdAt, boolean indexed, String sessionId, boolean sessionCreated) {
      this(id, createdAt, indexed, sessionId, sessionCreated, List.of());
    }
    public StoreResult(UUID id, Instant createdAt, boolean indexed) {
      this(id, createdAt, indexed, null, false);
    }
  }

  /** One session (or the entries without one, with the empty id) as the memory page shows it. */
  public record SessionInfo(String sessionId, long entries, Instant firstAt, Instant lastAt, boolean summarized,
      Instant summaryUpdatedAt, long buffered, String summaryError, TokenWindow window) {}

  /**
   * What recall returns in the modes that read the log.
   *
   * @param summary the condensed earlier conversation, or null
   * @param entries newest first
   */
  public record Recalled(String mode, String sessionId, String summary, Instant summaryUpdatedAt, List<Match> entries,
      TokenWindow window) {
    public Recalled(String mode, String sessionId, String summary, Instant summaryUpdatedAt, List<Match> entries) {
      this(mode, sessionId, summary, summaryUpdatedAt, entries, null);
    }
  }

  /**
   * The token-budget view of a recall.
   *
   * @param used tokens of the summary and the returned entries
   * @param summaryTokens the part of {@code used} that the summary takes
   * @param hidden entries that were left out because the budget was full
   * @param exceeds the newest entry alone is bigger than the budget and was returned anyway
   */
  public record TokenWindow(int used, int budget, String tokenizer, long hidden, boolean exceeds, int summaryTokens) {}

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
  private final MemorySettingsService settings;
  private final RagSettingsService retrieval;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transaction;
  private final EmbeddingProvider embeddings;
  private final MemorySummaryService summaries;
  private final Map<String, MemoryWriteStrategy> strategies;
  private final int maxEntryCharacters;
  private final long storeWaitMs;
  private final JsonMapper mapper = JsonMapper.builder().build();
  private CrateMetrics metrics = CrateMetrics.noop();

  public MemoryService(CrateRepository crates, CrateAccessService access, SourceRepository sources,
      IngestionJobRepository jobs, IngestionRunRepository runs, SourceItemRepository items,
      AcquisitionRecordRepository acquisitions, NormalizedDocumentRepository documents, DocumentChunkRepository chunks,
      AuditLogRepository audits, PipelineQueue queue, SearchIndex index, MemorySettingsService settings,
      RagSettingsService retrieval, JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager, List<MemoryWriteStrategy> strategies, EmbeddingProvider embeddings, MemorySummaryService summaries, TokenCounter tokens,
      EntityResolutionService entities, MemoryFactService facts, MemoryExtractionService extraction,
      MemoryStructureService structure, MemoryRecordFinder finder, PredicateResolutionService predicates,
      MemoryGraphService graph,
      @Value("${contextcrate.memory.max-entry-characters:64000}") int maxEntryCharacters,
      @Value("${contextcrate.memory.store-wait-ms:10000}") long storeWaitMs) {
    this.crates = crates; this.access = access; this.sources = sources; this.jobs = jobs; this.runs = runs;
    this.items = items; this.acquisitions = acquisitions; this.documents = documents; this.chunks = chunks;
    this.audits = audits; this.queue = queue; this.index = index; this.settings = settings; this.retrieval = retrieval; this.jdbc = jdbc;
    this.embeddings = embeddings;
    this.summaries = summaries;
    this.tokens = tokens;
    this.entities = entities;
    this.facts = facts;
    this.extraction = extraction;
    this.structure = structure;
    this.finder = finder;
    this.predicates = predicates;
    this.graph = graph;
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
  // Unless the crate waits, this returns once the entry is saved; indexing and reading it happen on the queue.
  public StoreResult store(UUID crateId, StoreRequest request) {
    requireMemory(crateId, CrateMember.Role.EDITOR);
    validate(request);
    long started = System.nanoTime();
    var strategyName = settings.current(crateId).getStrategy();
    var strategy = strategies.get(strategyName);
    if (strategy == null) throw new IllegalStateException("Unknown memory strategy " + strategyName);
    boolean sessionsOn = settings.current(crateId).isSessionsEnabled();
    boolean wait = settings.current(crateId).isWaitForStore();
    boolean sessionCreated = false;
    // A new conversation (sessions on, no id yet) may legitimately repeat what another one said.
    String sentSession = request.sessionId() == null || request.sessionId().isBlank() ? "" : request.sessionId();
    boolean deduplicate = !sessionsOn || !sentSession.isEmpty();
    if (sessionsOn && (request.sessionId() == null || request.sessionId().isBlank())) {
      request = new StoreRequest(request.content(), "sess-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
          request.role(), request.tags(), request.idempotencyKey(), request.clientTimestamp(), request.entities(), request.facts());
      sessionCreated = true;
    }
    String sessionId = request.sessionId() == null || request.sessionId().isBlank() ? null : request.sessionId();
    var records = strategy.records(request);
    StoreResult result = null;
    for (int i = 0; i < records.size(); i++) {
      var record = records.get(i);
      UUID id;
      if (record.idempotencyKey() != null && !record.idempotencyKey().isBlank())
        id = stable("memory:" + crateId + ":" + i + ":" + record.idempotencyKey());
      else if (deduplicate)
        id = stable("memory-content:" + crateId + ":" + i + ":"
            + Hashing.sha256(sentSession + "\0" + (record.role() == null ? "" : record.role()) + "\0" + record.content()));
      else id = UUID.randomUUID();
      StoreResult saved = save(crateId, id, record, wait);
      // Not waiting, only an entry stored before can have names already.
      var resolved = wait ? understand(crateId, id, saved.createdAt(), record) : entities.mentionsOf(crateId, id);
      if (!wait) readLater(crateId, id, record);
      if (result == null)
        result = new StoreResult(saved.id(), saved.createdAt(), saved.indexed(), sessionId, sessionCreated, resolved,
            facts.active(crateId) ? facts.conflictsFor(crateId, List.of(id)) : List.of());
    }
    summaries.onStored(crateId, sessionId);
    metrics.time("memory.store.duration", crateId, System.nanoTime() - started);
    return result;
  }

  /** What the agent sent along with an entry, kept for the background reading. */
  private record Stated(List<EntityResolutionService.EntityInput> entities, List<MemoryExtractionService.FactInput> facts) {}

  /** Queues the reading of names and facts; the queue keeps it across restarts. */
  private void readLater(UUID crateId, UUID id, StoreRequest request) {
    if ("off".equals(settings.current(crateId).getEntitySource())) return;
    if (entities.done(id) && (!facts.active(crateId) || facts.done(id))) return;
    jdbc.update("update normalized_document set memory_stated = ? where id = ?",
        mapper.writeValueAsString(new Stated(request.entities(), request.facts())), id);
    UUID runId = documents.findByIdAndCrateId(id, crateId).orElseThrow().getRunId();
    // A new key each time: storing an entry again repeats a reading that failed.
    queue.publish(PipelineMessage.create(crateId, WorkStage.MEMORY_READ, IngestionService.payload(crateId, runId, id),
        runId, crateId + ":memory-read:" + UUID.randomUUID(), INDEX_PRIORITY));
  }

  /** The queued half of a store call that did not wait. Called by the pipeline, which has no user. */
  public void read(UUID crateId, UUID id) {
    var document = documents.findByIdAndCrateId(id, crateId).filter(MemoryService::isEntry).orElse(null);
    if (document == null) return; // forgotten meanwhile
    var entry = entry(document);
    String json = jdbc.queryForObject("select memory_stated from normalized_document where id = ?", String.class, id);
    var stated = json == null ? new Stated(List.of(), List.of()) : mapper.readValue(json, Stated.class);
    understand(crateId, id, document.getCreatedAt(), new StoreRequest(entry.content(), entry.sessionId(), entry.role(),
        entry.tags(), null, entry.clientTimestamp(), stated.entities(), stated.facts()));
  }

  /** Resolves the names and records the facts of a saved entry; at most one model call for both. Fail-open. */
  private List<EntityResolutionService.Resolved> understand(UUID crateId, UUID id, Instant createdAt,
      StoreRequest record) {
    String source = settings.current(crateId).getEntitySource();
    if ("off".equals(source)) return List.of();
    try {
      boolean factsOn = facts.active(crateId), relations = factsOn && facts.relations(crateId);
      boolean namesDone = entities.done(id), factsDone = !factsOn || facts.done(id);
      List<EntityResolutionService.EntityInput> names = "server".equals(source) ? List.of() : record.entities();
      List<MemoryExtractionService.FactInput> stated = "server".equals(source) || !factsOn ? List.of() : record.facts();
      boolean namesKnown = !names.isEmpty(), factsKnown = !stated.isEmpty();
      boolean needNames = !namesKnown && !namesDone, needFacts = !factsKnown && !factsDone;
      if (!"agent".equals(source) && (needNames || needFacts)) {
        var extracted = extraction.extract(crateId, record.content(), record.role(), structure.types(crateId), needFacts,
            relations ? predicates.common(crateId, 30) : null);
        if (extracted != null) {
          if (needNames) { names = extracted.entities(); namesKnown = true; }
          if (needFacts) { stated = extracted.facts(); factsKnown = true; }
        }
      }
      // Every subject of a fact has to be resolved too.
      var all = new ArrayList<>(names);
      var known = names.stream().map(n -> EntityNames.normalize(n.name())).collect(Collectors.toSet());
      if (!factsDone)
        for (var fact : stated)
          if (!MemoryFactService.isSelf(fact.subject()) && known.add(EntityNames.normalize(fact.subject())))
            all.add(new EntityResolutionService.EntityInput(fact.subject(), null, fact.statement()));
      // So has every object: it is the record the subject is connected to.
      if (!factsDone && relations)
        for (var fact : stated)
          if (fact.object() != null && !fact.object().isBlank() && !MemoryFactService.isSelf(fact.object())
              && known.add(EntityNames.normalize(fact.object())))
            all.add(new EntityResolutionService.EntityInput(fact.object(), null, fact.statement()));
      var resolved = entities.resolve(crateId, id, record.content(), all, namesKnown);
      if (!factsDone) {
        var learned = relations ? predicates.learn(crateId, wordings(stated, known)) : List.<String>of();
        facts.record(crateId, id, createdAt, stated, factsKnown);
        facts.adopt(crateId, learned);
      }
      return resolved;
    } catch (RuntimeException e) {
      log.warn("Reading names and facts failed: crate={}, entry={}: {}", crateId, id, e.toString());
      return List.of();
    }
  }

  /** The predicates of the statements that connect two things. */
  private static List<PredicateResolutionService.Wording> wordings(List<MemoryExtractionService.FactInput> stated,
      java.util.Set<String> names) {
    var wordings = new ArrayList<PredicateResolutionService.Wording>();
    for (var fact : stated) {
      boolean predicate = fact.predicate() != null && !fact.predicate().isBlank();
      String wording = predicate ? fact.predicate() : fact.field();
      if (wording == null || wording.isBlank()) continue;
      if (predicate || fact.object() != null && !fact.object().isBlank()
          || fact.value() != null && names.contains(EntityNames.normalize(fact.value())))
        wordings.add(new PredicateResolutionService.Wording(wording, fact.statement()));
    }
    return wordings;
  }

  private StoreResult save(UUID crateId, UUID id, StoreRequest record, boolean wait) {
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
    boolean indexed = wait ? awaitIndexed(id) : documents.existsByIdAndIndexedTrue(id);
    if (wait && !indexed) metrics.count("memory.store.wait_timeouts", crateId);
    return new StoreResult(id, written.createdAt(), indexed);
  }

  /** @param runId the run that has to be indexed, or null when the entry existed already */
  private record Written(Instant createdAt, UUID runId) {}

  private tech.wenisch.contextcrate.role.PermissionService permissions;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setPermissions(tech.wenisch.contextcrate.role.PermissionService permissions) { this.permissions = permissions; }

  private Written write(UUID crateId, UUID id, StoreRequest request) {
    var existing = documents.findByIdAndCrateId(id, crateId).orElse(null);
    if (existing != null) return new Written(existing.getCreatedAt(), null);
    if (permissions != null) {
      var allowed = permissions.forCrate(crateId);
      if (allowed.limit(tech.wenisch.contextcrate.role.Limit.DOCUMENTS) > 0) allowed.requireRoom(tech.wenisch.contextcrate.role.Limit.DOCUMENTS, documents.countByCrateIdAndCurrentVersionTrue(crateId));
    }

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
    documents.saveAndFlush(document);
    String tokenizer = settings.current(crateId).getTokenizer();
    jdbc.update("update normalized_document set memory_session_id = ?, memory_tokens = ?, memory_tokenizer = ? where id = ?",
        request.sessionId() == null || request.sessionId().isBlank() ? null : request.sessionId(),
        tokens.cost(tokenizer, content), tokenizer, id);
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

  public List<EntityResolutionService.Resolved> entitiesOf(UUID crateId, UUID entryId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    return entities.mentionsOf(crateId, entryId);
  }

  public List<EntityResolutionService.Entity> entities(UUID crateId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    return entities.entities(crateId);
  }

  public List<EntityResolutionService.Resolved> pendingEntities(UUID crateId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    return entities.pending(crateId);
  }

  /** The user's answer to a pending name; see {@link EntityResolutionService#answer}. */
  public EntityResolutionService.Resolved resolveEntity(UUID crateId, UUID mentionId, UUID entityId, boolean createNew) {
    requireMemory(crateId, CrateMember.Role.EDITOR);
    var resolved = entities.answer(crateId, mentionId, entityId, createNew);
    facts.attachWaiting(crateId);
    return resolved;
  }

  public MemoryFactService.Conflict resolveConflict(UUID crateId, UUID conflictId, UUID currentFactId, boolean bothTrue) {
    requireMemory(crateId, CrateMember.Role.EDITOR);
    return facts.resolve(crateId, conflictId, currentFactId, bothTrue);
  }

  public List<MemoryFactService.Conflict> openConflicts(UUID crateId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    return facts.openConflicts(crateId);
  }

  /** Every fact of the crate, current and past. */
  public List<MemoryFactService.Fact> allFacts(UUID crateId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    return facts.all(crateId);
  }

  /** Current facts and history of whoever {@code name} means; blank or "user" is the human user. */
  public List<MemoryFactService.Fact> factsAbout(UUID crateId, String name) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    return subjects(crateId, name).stream().flatMap(id -> facts.factsOf(crateId, id).stream()).toList();
  }

  /**
   * What whoever {@code name} means is connected to.
   *
   * @param hops how many connections to follow, or null for the crate's setting
   */
  public List<MemoryFactService.Connection> connections(UUID crateId, String name, Integer hops) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    if (hops != null && (hops < 1 || hops > MemorySettings.MAX_HOP_DEPTH))
      throw new IllegalArgumentException("hops must be between 1 and " + MemorySettings.MAX_HOP_DEPTH);
    var configured = settings.current(crateId);
    if (!configured.isRelationsEnabled() || !facts.active(crateId)) return List.of();
    return graph.paths(crateId, subjects(crateId, name), hops == null ? configured.getHopDepth() : hops).stream()
        .limit(configured.getMaxPaths()).map(p -> new MemoryFactService.Connection(p.line(), p.sources())).toList();
  }

  private List<UUID> subjects(UUID crateId, String name) {
    var subjects = facts.subjects(crateId, name);
    // An unknown name, such as "my dog", is looked up the way recall does it.
    if (subjects.isEmpty()) {
      var found = finder.find(crateId, name);
      subjects = found.named().isEmpty() ? found.possible() : found.named();
    }
    return subjects;
  }

  /** The facts to show with recalled entries; in token window mode they stay within the reserved share. */
  public MemoryFactService.Knowledge factsFor(UUID crateId, List<UUID> entryIds, String query) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    var configured = settings.current(crateId);
    boolean window = "token-budget".equals(configured.getMode());
    return facts.knowledge(crateId, entryIds, query, window ? configured.getTokenBudget() / 10 : -1,
        text -> tokens.count(configured.getTokenizer(), text));
  }

  /** Time-ordered browsing straight from the database, with the true total. */
  public Page list(UUID crateId, int limit, int offset, boolean newestFirst) {
    return list(crateId, limit, offset, newestFirst, null);
  }

  /** @param sessionId only the entries of this session; null for all, the empty id for those without a session */
  public Page list(UUID crateId, int limit, int offset, boolean newestFirst, String sessionId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    var filter = MemoryScope.filter(crateId, sessionId != null, sessionId);
    String where = " from normalized_document where " + filter.sql();
    long total = jdbc.queryForObject("select count(*)" + where, Long.class, filter.array());
    List<Object> args = new ArrayList<>(filter.args());
    args.add(limit);
    args.add(Math.max(0, offset));
    List<UUID> ids = jdbc.queryForList("select id" + where + " order by created_at " + (newestFirst ? "desc" : "asc")
        + ", id limit ? offset ?", UUID.class, args.toArray());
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
    if (!"smart".equals(configured.getMode())) return recallFor(crateId, query, limit, mode, null).entries();
    if (query == null || query.isBlank()) throw new IllegalArgumentException("query is required");
    String search = mode == null || mode.isBlank() ? configuredMode(crateId) : mode;
    var request = new SearchIndex.SearchRequest(crateId, query, Math.min(limit * 3, 100), null, "chunk", search);
    if ("fusion".equals(search)) request = request.withVectorWeight(retrieval.current(crateId).getFusionVectorWeight());
    var hits = index.search(request).hits();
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

  public boolean sessionsEnabled(UUID crateId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    return settings.current(crateId).isSessionsEnabled();
  }

  /** @return smart, last-k or full: what {@link #recall} returns for this crate */
  public String recallMode(UUID crateId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    return settings.current(crateId).getMode();
  }

  /**
   * Recall for every mode. In full and last-k mode the entries come from the log (of one session when sessions are
   * on and an id is given) and, with the summary memory on, are the buffer behind the summary.
   */
  public Recalled recallFor(UUID crateId, String query, int limit, String mode, String sessionId)
      throws IOException, InterruptedException {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    var configured = settings.current(crateId);
    String memoryMode = configured.getMode();
    if ("smart".equals(memoryMode))
      return new Recalled(memoryMode, sessionId, null, null, recall(crateId, query, limit, mode));
    boolean sessionsOn = configured.isSessionsEnabled();
    boolean scoped = sessionsOn && sessionId != null && !sessionId.isBlank();
    return readLog(crateId, configured, sessionsOn, scoped, scoped ? sessionId : "", scoped ? sessionId : null);
  }

  /** Reads one scope of the log; {@code scoped} false reads the whole crate, {@code scope} is empty for entries without a session. */
  private Recalled readLog(UUID crateId, MemorySettings configured, boolean sessionsOn,
      boolean scoped, String scope, String resultSession) {
    String memoryMode = configured.getMode();
    String summary = null;
    Instant summaryUpdatedAt = null;
    var filter = MemoryScope.filter(crateId, scoped, scope);
    if (summaries.active(crateId)) {
      // Whole-crate scope when sessions are on but no id was given: no summary belongs to that.
      var snapshot = sessionsOn && !scoped ? null : summaries.snapshot(crateId, scope);
      if (snapshot != null && snapshot.summary() != null) {
        summary = snapshot.summary();
        summaryUpdatedAt = snapshot.updatedAt();
        if (snapshot.summarizedThrough() != null)
          filter = filter.and("created_at > ?", java.sql.Timestamp.from(snapshot.summarizedThrough()));
      }
    }
    if ("token-budget".equals(memoryMode))
      return tokenWindow(crateId, configured, filter, resultSession, summary, summaryUpdatedAt);
    int count = "last-k".equals(memoryMode) ? configured.getLastK() : FULL_FETCH_CAP;
    List<Object> args = new ArrayList<>(filter.args());
    args.add(count);
    List<UUID> ids = jdbc.queryForList("select id from normalized_document where " + filter.sql()
        + " order by created_at desc, id limit ?", UUID.class, args.toArray());
    var found = byId(ids);
    var matches = ids.stream().map(found::get).filter(java.util.Objects::nonNull)
        .map(document -> new Match(entry(document), document.getBody(), 0f)).toList();
    return new Recalled(memoryMode, resultSession, summary, summaryUpdatedAt, matches);
  }

  /**
   * The newest entries whose summed token cost fits the budget; the oldest are left out (not deleted). The summary,
   * if any, is paid for first. The newest entry is always returned, even when it alone is over the budget.
   */
  private Recalled tokenWindow(UUID crateId, MemorySettings configured,
      MemoryScope.Filter filter, String sessionId, String summary, Instant summaryUpdatedAt) {
    String tokenizer = configured.getTokenizer();
    int configuredBudget = configured.getTokenBudget();
    // A tenth is kept free for the known facts that recall adds.
    int budget = configuredBudget - (facts.any(crateId) ? configuredBudget / 10 : 0);
    int summaryTokens = summary == null ? 0 : tokens.count(tokenizer, summary);
    int used = summaryTokens;
    List<UUID> selected = new ArrayList<>();
    boolean exceeds = false;
    boolean full = false;
    final int batch = 200;
    for (int offset = 0; offset < FULL_FETCH_CAP && !full; offset += batch) {
      List<Object> args = new ArrayList<>(filter.args());
      args.add(batch);
      args.add(offset);
      var rows = jdbc.queryForList("select id, memory_tokens, memory_tokenizer from normalized_document where "
          + filter.sql() + " order by created_at desc, id limit ? offset ?", args.toArray());
      if (rows.isEmpty()) break;
      for (var row : rows) {
        UUID id = (UUID) row.get("id");
        Number stored = (Number) row.get("memory_tokens");
        int cost;
        if (stored != null && tokenizer.equals(row.get("memory_tokenizer"))) cost = stored.intValue();
        else {
          // Stored before the mode existed, or counted with another tokenizer: count once and keep the result.
          String body = jdbc.queryForObject("select body from normalized_document where id = ?", String.class, id);
          cost = tokens.cost(tokenizer, body);
          jdbc.update("update normalized_document set memory_tokens = ?, memory_tokenizer = ? where id = ?",
              cost, tokenizer, id);
        }
        if (selected.isEmpty() && used + cost > budget) exceeds = true;
        else if (used + cost > budget) {
          full = true;
          break;
        }
        selected.add(id);
        used += cost;
      }
    }
    long total = jdbc.queryForObject("select count(*) from normalized_document where " + filter.sql(), Long.class,
        filter.args().toArray());
    var found = byId(selected);
    var matches = selected.stream().map(found::get).filter(java.util.Objects::nonNull)
        .map(document -> new Match(entry(document), document.getBody(), 0f)).toList();
    return new Recalled("token-budget", sessionId, summary, summaryUpdatedAt, matches,
        new TokenWindow(used, configuredBudget, tokenizer, Math.max(0, total - selected.size()), exceeds, summaryTokens));
  }

  /** The sessions of a memory crate, newest activity first, for the memory page. */
  public List<SessionInfo> sessions(UUID crateId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    record Row(String id, long entries, Instant first, Instant last) {}
    var rows = jdbc.query("select coalesce(memory_session_id, ''), count(*), min(created_at), max(created_at)"
        + " from normalized_document where " + MemoryScope.ENTRY_FILTER
        + " group by coalesce(memory_session_id, '') order by max(created_at) desc limit 500",
        (rs, i) -> new Row(rs.getString(1), rs.getLong(2), rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant()), crateId);
    var configured = settings.current(crateId);
    boolean sessionsOn = configured.isSessionsEnabled();
    List<SessionInfo> result = new ArrayList<>();
    for (var row : rows) {
      String scope = sessionsOn ? row.id() : "";
      var snapshot = summaries.snapshot(crateId, scope);
      boolean summarized = snapshot != null && snapshot.summary() != null;
      long buffered = summarized ? summaries.bufferSize(crateId, sessionsOn, scope) : row.entries();
      result.add(new SessionInfo(row.id(), row.entries(), row.first(), row.last(), summarized,
          snapshot == null ? null : snapshot.updatedAt(), buffered, snapshot == null ? null : snapshot.error(),
          window(crateId, configured, sessionsOn, row.id())));
    }
    return result;
  }

  private TokenWindow window(UUID crateId, MemorySettings configured, boolean sessionsOn,
      String sessionId) {
    if (!"token-budget".equals(configured.getMode())) return null;
    return readLog(crateId, configured, sessionsOn, sessionsOn, sessionsOn ? sessionId : "", sessionId).window();
  }

  /** What recall returns for one session of the memory page: the window and which entries are inside it. */
  public Recalled windowOf(UUID crateId, String sessionId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    var configured = settings.current(crateId);
    if (!"token-budget".equals(configured.getMode())) return null;
    boolean sessionsOn = configured.isSessionsEnabled();
    return readLog(crateId, configured, sessionsOn, sessionsOn, sessionsOn ? (sessionId == null ? "" : sessionId) : "", sessionId);
  }

  /** Stored token cost per entry; entries that have not been counted with the current tokenizer are missing. */
  public java.util.Map<UUID, Integer> tokenCosts(UUID crateId, List<UUID> ids) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    var tokenizer = settings.current(crateId).getTokenizer();
    var result = new java.util.HashMap<UUID, Integer>();
    for (UUID id : ids) {
      var rows = jdbc.queryForList("select memory_tokens, memory_tokenizer from normalized_document where id = ? and crate_id = ?", id, crateId);
      if (!rows.isEmpty() && rows.getFirst().get("memory_tokens") != null && tokenizer.equals(rows.getFirst().get("memory_tokenizer")))
        result.put(id, ((Number) rows.getFirst().get("memory_tokens")).intValue());
    }
    return result;
  }

  /** The summary state of one session, or of the whole crate when sessions are off. */
  public MemorySummaryService.Snapshot summary(UUID crateId, String sessionId) {
    requireMemory(crateId, CrateMember.Role.VIEWER);
    boolean sessionsOn = settings.current(crateId).isSessionsEnabled();
    return summaries.snapshot(crateId, sessionsOn ? (sessionId == null ? "" : sessionId) : "");
  }

  /** Gives entries that were restored from a backup the session column that their metadata already names. */
  public void backfillSessions(UUID crateId) {
    for (var row : jdbc.queryForList("select id, metadata_json from normalized_document where crate_id = ? and "
        + "identity_uri like 'memory://%' and memory_session_id is null", crateId)) {
      try {
        var session = mapper.readTree((String) row.get("metadata_json")).path("sessionId");
        if (session.isString() && !session.asString().isBlank())
          jdbc.update("update normalized_document set memory_session_id = ? where id = ?", session.asString(), row.get("id"));
      } catch (RuntimeException ignored) {
        // An entry with unreadable metadata simply stays without a session.
      }
    }
  }

  private String configuredMode(UUID crateId) {
    try (var ignored = CrateContext.use(crateId)) {
      return embeddings.available() ? retrieval.current(crateId).getRetrievalMode() : "lexical";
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
    if (deleted) {
      facts.prune(crateId);
      entities.prune(crateId);
    }
    index.delete(crateId, id);
    if (!deleted) throw unknown(id);
    metrics.count("memory.forget.count", crateId);
    log.info("Memory entry forgotten: crate={}, entry={}", crateId, id);
  }

  void requireMemory(UUID crateId, CrateMember.Role role) {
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

  static String actor() {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null) return "system";
    return authentication.getPrincipal() instanceof ApiKeyPrincipal key ? key.name() : authentication.getName();
  }
}
