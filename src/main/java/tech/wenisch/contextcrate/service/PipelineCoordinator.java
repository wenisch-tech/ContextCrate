package tech.wenisch.contextcrate.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tech.wenisch.contextcrate.config.ContextCrateProperties;
import tech.wenisch.contextcrate.crawl.HttpCrawler;
import tech.wenisch.contextcrate.git.GitSourceRetriever;
import tech.wenisch.contextcrate.domain.PipelineTypes.WorkStage;
import tech.wenisch.contextcrate.queue.*;
import tech.wenisch.contextcrate.repository.IngestionRunRepository;

@Component
public class PipelineCoordinator {
  private static final Logger log = LoggerFactory.getLogger(PipelineCoordinator.class);
  private final PipelineQueue queue;
  private final ObjectMapper mapper;
  private final HttpCrawler crawler;
  private final GitSourceRetriever git;
  private final DocumentParser parser;
  private final ExtractionService extractor;
  private final DocumentIndexer indexer;
  private final ContextCrateProperties properties;
  private final MeterRegistry metrics;
  private final IngestionRunRepository runs;
  private ImageDescriptionWorker imageWorker;
  private tech.wenisch.contextcrate.objectstorage.ObjectStorageRetriever objectStorage;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setObjectStorage(tech.wenisch.contextcrate.objectstorage.ObjectStorageRetriever retriever) {
    this.objectStorage = retriever;
  }

  private tech.wenisch.contextcrate.nextcloud.NextcloudRetriever nextcloud;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setNextcloud(tech.wenisch.contextcrate.nextcloud.NextcloudRetriever retriever) {
    this.nextcloud = retriever;
  }
  private tech.wenisch.contextcrate.evaluation.EvaluationService evaluation;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setImageWorker(ImageDescriptionWorker worker) {
    this.imageWorker = worker;
  }
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setEvaluation(tech.wenisch.contextcrate.evaluation.EvaluationService evaluation) {
    this.evaluation = evaluation;
  }
  private final ThreadPoolExecutor executor;
  /** Claimed work that is queued or running here. Its lease is renewed so that nobody claims it a second time. */
  private final java.util.Set<UUID> inFlight = ConcurrentHashMap.newKeySet();
  private ScheduledExecutorService leaseRenewer;
  /** Striped by document id: several INDEX items of one document must not write its derived rows at once. */
  private final java.util.concurrent.locks.Lock[] documentLocks =
      java.util.stream.Stream.generate(java.util.concurrent.locks.ReentrantLock::new)
          .limit(64).toArray(java.util.concurrent.locks.Lock[]::new);
  private tech.wenisch.contextcrate.metrics.CrateMetrics cm;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setMetrics(tech.wenisch.contextcrate.metrics.CrateMetrics metrics) {
    this.cm = metrics;
  }

  @org.springframework.beans.factory.annotation.Autowired
  public PipelineCoordinator(
      PipelineQueue queue,
      ObjectMapper mapper,
      HttpCrawler crawler,
      GitSourceRetriever git,
      DocumentParser parser,
      ExtractionService extractor,
      DocumentIndexer indexer,
      ContextCrateProperties properties,
      MeterRegistry metrics,
      IngestionRunRepository runs) {
    this.queue = queue;
    this.mapper = mapper;
    this.crawler = crawler;
    this.git = git;
    this.parser = parser;
    this.extractor = extractor;
    this.indexer = indexer;
    this.properties = properties;
    this.metrics = metrics;
    this.cm = new tech.wenisch.contextcrate.metrics.CrateMetrics(metrics, null, 100);
    this.runs = runs;
    int concurrency = properties.worker().concurrency();
    var sequence = new java.util.concurrent.atomic.AtomicInteger();
    this.executor =
        new ThreadPoolExecutor(
            concurrency,
            concurrency,
            30,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(concurrency * 4),
            r -> {
              Thread t = new Thread(r, "contextcrate-worker-" + sequence.incrementAndGet());
              t.setDaemon(true);
              return t;
            },
            new ThreadPoolExecutor.AbortPolicy());
  }

  public PipelineCoordinator(
      PipelineQueue queue,ObjectMapper mapper,HttpCrawler crawler,DocumentParser parser,
      ExtractionService extractor,DocumentIndexer indexer,ContextCrateProperties properties,
      MeterRegistry metrics) {
    this(queue,mapper,crawler,null,parser,extractor,indexer,properties,metrics,null);
  }

  /** Each of these waits for a model: more would leave too few workers for the indexing that recall needs. */
  private static final int MAX_MEMORY_READS = 2;
  private final java.util.concurrent.atomic.AtomicInteger memoryReads = new java.util.concurrent.atomic.AtomicInteger();
  private tech.wenisch.contextcrate.memory.MemoryService memory;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setMemory(tech.wenisch.contextcrate.memory.MemoryService memory) { this.memory = memory; }

  @Scheduled(fixedDelayString = "${contextcrate.worker.poll-delay-ms:250}")
  public void poll() {
    for (WorkStage stage : WorkStage.values())
      if (supports(stage) && executor.getQueue().remainingCapacity() > 0
          && (stage != WorkStage.MEMORY_READ || memoryReads.get() < MAX_MEMORY_READS))
        queue
            .claim(stage)
            .ifPresent(
                message -> {
                  inFlight.add(message.id());
                  if (stage == WorkStage.MEMORY_READ) memoryReads.incrementAndGet();
                  try {
                    executor.execute(() -> {
                      try {
                        process(message);
                      } finally {
                        inFlight.remove(message.id());
                        if (stage == WorkStage.MEMORY_READ) memoryReads.decrementAndGet();
                      }
                    });
                  } catch (RejectedExecutionException e) {
                    inFlight.remove(message.id());
                    if (stage == WorkStage.MEMORY_READ) memoryReads.decrementAndGet();
                    queue.retry(message.id(), Duration.ZERO, "Local worker queue is full");
                  }
                });
  }

  /** A dedicated thread: a long scheduled job elsewhere must not delay renewal past the lease. */
  @jakarta.annotation.PostConstruct
  void startLeaseRenewal() {
    long period = Math.max(1000, properties.worker().leaseSeconds() * 1000L / 3);
    leaseRenewer = Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "contextcrate-lease");
      t.setDaemon(true);
      return t;
    });
    leaseRenewer.scheduleWithFixedDelay(this::renewLeases, period, period, TimeUnit.MILLISECONDS);
  }

  void renewLeases() {
    try {
      if (!inFlight.isEmpty()) queue.renew(java.util.List.copyOf(inFlight));
    } catch (Exception e) {
      // Must not escape: an exception would cancel all further renewals.
      log.warn("Could not renew pipeline work leases: {}", e.toString());
    }
  }

  private void index(PipelinePayload payload) throws Exception {
    var lock = documentLocks[Math.floorMod(payload.entityId().hashCode(), documentLocks.length)];
    lock.lockInterruptibly();
    try {
      indexer.index(payload); // the transaction commits before the lock is released
    } finally {
      lock.unlock();
    }
  }

  private boolean supports(WorkStage stage) {
    String role = properties.role();
    return role.equals("all")
        || switch (stage) {
          case WEB_FETCH -> role.equals("source-web") || role.equals("crawler-http");
          case GIT_FETCH -> role.equals("source-git");
          case OBJECT_FETCH -> role.equals("source-s3");
          case NEXTCLOUD_FETCH -> role.equals("source-nextcloud");
          case BROWSER_FETCH -> role.equals("crawler-browser");
          case PARSE, DISCOVERY -> role.equals("parser");
          case EXTRACT -> role.equals("extractor");
          case INDEX -> role.equals("indexer");
          case IMAGE_DESCRIBE -> role.equals("parser") || role.equals("indexer");
          case EVALUATE, MEMORY_READ -> role.equals("indexer");
        };
  }

  private void process(PipelineMessage message) {
    long started = System.nanoTime();
    try {
      PipelinePayload payload = mapper.readValue(message.payload(), PipelinePayload.class);
      UUID crateId = payload.crateId();
      if (crateId == null) {
        if (runs == null) throw new IllegalStateException("Run repository is required for schema-v1 work");
        crateId = runs.findById(payload.runId()).orElseThrow().getCrateId();
        payload = new PipelinePayload(crateId, payload.runId(), payload.entityId());
      }
      if (!message.crateId().equals(crateId))
        throw new IllegalArgumentException("Queue envelope and payload use different crates");
      // Handlers and everything they call resolve per-crate settings from this context; without it a worker thread
      // would silently use the legacy crate.
      try (var ignoredCrate = tech.wenisch.contextcrate.config.CrateContext.use(crateId)) {
      switch (message.stage()) {
        case WEB_FETCH -> crawler.fetch(payload, false);
        case GIT_FETCH -> {
          if (git == null) throw new IllegalStateException("Git source worker is unavailable");
          git.fetch(payload);
        }
        case OBJECT_FETCH -> {
          if (objectStorage == null) throw new IllegalStateException("Object storage source worker is unavailable");
          objectStorage.fetch(payload);
        }
        case NEXTCLOUD_FETCH -> {
          if (nextcloud == null) throw new IllegalStateException("Nextcloud source worker is unavailable");
          nextcloud.fetch(payload);
        }
        case BROWSER_FETCH -> crawler.fetch(payload, true);
        case PARSE -> parser.parse(payload);
        case EXTRACT -> extractor.extract(payload);
        case INDEX -> index(payload);
        case IMAGE_DESCRIBE -> {
          if (imageWorker == null) throw new IllegalStateException("Image worker is unavailable");
          imageWorker.describe(payload);
        }
        case EVALUATE -> {
          if (evaluation == null) throw new IllegalStateException("Evaluation worker is unavailable");
          evaluation.evaluate(crateId, payload.entityId());
        }
        case MEMORY_READ -> {
          if (memory == null) throw new IllegalStateException("Memory worker is unavailable");
          memory.read(crateId, payload.entityId());
        }
        case DISCOVERY -> {}
      }
      }
      queue.acknowledge(message.id());
      log.info("Pipeline work completed: id={}, stage={}, run={}, crate={}, attempt={}",
          message.id(), message.stage(), message.correlationId(), crateId, message.attempts());
      cm.count("pipeline.completed", message.crateId(), "stage", message.stage().name());
    } catch (Exception e) {
      var refused = tech.wenisch.contextcrate.role.LimitExceededException.in(e);
      if (refused != null && runs != null) {
        // Trying again cannot help: the run ends with the reason.
        runs.findById(message.correlationId()).ifPresent(run -> {
          run.stop(refused.getMessage());
          runs.save(run);
        });
        queue.acknowledge(message.id());
        log.warn("Pipeline work refused: id={}, stage={}, run={}, crate={}: {}", message.id(), message.stage(),
            message.correlationId(), message.crateId(), refused.getMessage());
        cm.count("pipeline.failed", message.crateId(), "stage", message.stage().name());
        return;
      }
      String error =
          switch (message.stage()) {
            case WEB_FETCH, GIT_FETCH, OBJECT_FETCH, NEXTCLOUD_FETCH, BROWSER_FETCH ->
                tech.wenisch.contextcrate.util.FetchErrors.explain(e);
            default -> safe(e);
          };
      queue.retry(
          message.id(),
          Duration.ofSeconds(Math.min(300, 1L << Math.min(message.attempts(), 8))),
          error);
      boolean dead = message.attempts() >= properties.worker().maxAttempts();
      cm.count(dead ? "pipeline.dead_lettered" : "pipeline.retries", message.crateId(), "stage", message.stage().name());
      if (dead) {
        log.error("Pipeline work dead-lettered: id={}, stage={}, run={}, crate={}, attempts={}, error={}",
            message.id(), message.stage(), message.correlationId(), message.crateId(),
            message.attempts(), error);
      } else {
        log.warn("Pipeline work failed and will be retried: id={}, stage={}, run={}, crate={}, attempt={}, error={}",
            message.id(), message.stage(), message.correlationId(), message.crateId(),
            message.attempts(), error);
      }
      cm.count("pipeline.failed", message.crateId(), "stage", message.stage().name());
    } finally {
      cm.time("pipeline.duration", message.crateId(), System.nanoTime() - started,
          "stage", message.stage().name());
    }
  }

  private static String safe(Exception e) {
    StringBuilder detail = new StringBuilder();
    for (Throwable cause = e; cause != null; cause = cause.getCause()) {
      String message = cause.getMessage();
      if (message == null || message.isBlank()) continue;
      if (!detail.isEmpty()) detail.append("; caused by: ");
      detail.append(message);
      if (detail.length() >= 4000) break;
    }
    return detail.isEmpty() ? e.getClass().getSimpleName() : detail.substring(0, Math.min(4000, detail.length()));
  }

  @jakarta.annotation.PreDestroy
  void shutdown() {
    executor.shutdown();
    try {
      if (!executor.awaitTermination(10, TimeUnit.SECONDS)) executor.shutdownNow();
    } catch (InterruptedException e) {
      executor.shutdownNow();
      Thread.currentThread().interrupt();
    }
    if (leaseRenewer != null) leaseRenewer.shutdownNow(); // last: draining work keeps its lease
  }
}
