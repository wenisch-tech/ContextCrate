package tech.wenisch.contextcrate.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.domain.PipelineTypes.RunStatus;
import tech.wenisch.contextcrate.domain.PipelineTypes.WorkStatus;
import tech.wenisch.contextcrate.evaluation.EvaluationAdminService;
import tech.wenisch.contextcrate.evaluation.EvaluationSettingsService;
import tech.wenisch.contextcrate.feedback.FeedbackAdminService;
import tech.wenisch.contextcrate.index.SearchIndex;
import tech.wenisch.contextcrate.repository.*;

/**
 * What the Overview page shows besides the live metrics: the next thing to do, the sources by type,
 * the RAG setup and, for owners, the quality of the answers. Every value comes from stored data.
 */
@Service
public class CrateDashboardService {
  private static final Logger log = LoggerFactory.getLogger(CrateDashboardService.class);
  private static final DateTimeFormatter WHEN =
      DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.ENGLISH).withZone(ZoneId.systemDefault());
  private static final int QUALITY_DAYS = 7;

  /** {@code tone} is good, busy, warn or bad; {@code href} is null when the viewer cannot act. */
  public record Status(String tone, String title, String detail, String action, String href) {}

  public record SourceGroup(String label, String icon, long sources, long documents, String state,
      String tone, String href) {}

  public record Option(String name, boolean on) {}

  public record OptionGroup(String title, List<Option> options) {}

  public record Fact(String label, String value) {}

  /** {@code facts} is empty when nothing has been measured yet. */
  public record Quality(boolean evaluationEnabled, boolean feedbackEnabled, long unanswered,
      List<Fact> facts) {}

  public record Overview(boolean memory, Status status, List<SourceGroup> sources,
      List<OptionGroup> setup, List<Fact> models, Quality quality) {}

  private final SourceService sources;
  private final IngestionJobRepository jobs;
  private final IngestionRunRepository runs;
  private final PipelineWorkItemRepository work;
  private final NormalizedDocumentRepository documents;
  private final SearchIndex index;
  private final RagSettingsService ragSettings;
  private final RuntimeProviderSettings providers;
  private final EvaluationSettingsService evaluationSettings;
  private final EvaluationAdminService evaluations;
  private final FeedbackAdminService feedback;

  public CrateDashboardService(SourceService sources, IngestionJobRepository jobs,
      IngestionRunRepository runs, PipelineWorkItemRepository work,
      NormalizedDocumentRepository documents, SearchIndex index, RagSettingsService ragSettings,
      RuntimeProviderSettings providers, EvaluationSettingsService evaluationSettings,
      EvaluationAdminService evaluations, FeedbackAdminService feedback) {
    this.sources = sources; this.jobs = jobs; this.runs = runs; this.work = work;
    this.documents = documents; this.index = index; this.ragSettings = ragSettings;
    this.providers = providers; this.evaluationSettings = evaluationSettings;
    this.evaluations = evaluations; this.feedback = feedback;
  }

  public Overview overview(Crate crate, CrateMember.Role role) {
    UUID id = crate.getId();
    boolean memory = crate.getKind() == Crate.Kind.MEMORY;
    boolean owner = role.includes(CrateMember.Role.OWNER);
    var summaries = sources.summaries(id).stream()
        .filter(value -> !value.source().getConnectorType().internal()).toList();
    RagSettings rag = ragSettings.current(id);
    Quality quality = owner && !memory ? quality(id, rag) : null;
    return new Overview(memory, status(id, role, memory, summaries, quality), groups(id, summaries),
        setup(id, memory, rag), models(id), quality);
  }

  private Status status(UUID id, CrateMember.Role role, boolean memory,
      List<SourceService.SourceSummary> summaries, Quality quality) {
    String base = "/crates/" + id;
    boolean editor = role.includes(CrateMember.Role.EDITOR);
    long count = documents.countByCrateIdAndCurrentVersionTrue(id);
    if (!index.health(id).healthy())
      return new Status("bad", "Search is unavailable",
          "The search index does not respond, so questions cannot be answered.", "Open operations",
          base + "/operations");
    if (!memory && summaries.isEmpty())
      return new Status("warn", "This crate has no sources yet",
          "Connect a website, Git repository, bucket or Nextcloud folder.",
          editor ? "Add a source" : null, editor ? base + "/sources/new" : null);
    if (!memory && jobs.countByCrateId(id) == 0) {
      var first = summaries.getFirst().source();
      return new Status("warn", "Nothing is being read yet",
          "\"" + first.getName() + "\" has no ingestion job.", editor ? "Create a job" : null,
          editor ? base + "/sources/" + first.getId() + "/ingestion-jobs/new" : null);
    }
    var failed = summaries.stream().filter(value -> value.latestRun() != null
        && value.latestRun().getStatus() == RunStatus.FAILED).toList();
    if (!failed.isEmpty()) {
      var first = failed.getFirst();
      return new Status("bad", failed.size() == 1
          ? "The last run of \"" + first.source().getName() + "\" failed"
          : failed.size() + " sources failed on their last run",
          "Their documents may be missing or out of date.", "View the run",
          base + "/runs/" + first.latestRun().getId());
    }
    if (runs.countByCrateIdAndStatusIn(id, List.of(RunStatus.RUNNING, RunStatus.PAUSED)) > 0)
      return new Status("busy", "Ingestion is running",
          "New and changed documents become searchable as they are indexed.", memory ? "Open operations" : "View sources",
          base + (memory ? "/operations" : "/sources"));
    long broken = work.countByCrateIdAndStatusIn(id,
        List.of(WorkStatus.FAILED, WorkStatus.DEAD_LETTERED));
    if (broken > 0)
      return new Status("warn", broken + (broken == 1 ? " work item failed" : " work items failed"),
          "Part of the content did not make it through the pipeline.", "Open operations",
          base + "/operations");
    long unindexed = documents.countByCrateIdAndCurrentVersionTrueAndIndexedFalse(id);
    if (unindexed > 0)
      return new Status("warn",
          unindexed + (unindexed == 1 ? " document is" : " documents are") + " not searchable",
          "They are stored but not in the search index.", "View documents", base + "/documents");
    if (count == 0)
      return memory
          ? new Status("warn", "This memory is empty",
              "Connect an agent to the memory MCP endpoint of this crate.", null, null)
          : new Status("warn", "No documents yet", "Start an ingestion job to read your sources.",
              "View sources", base + "/sources");
    if (quality != null && quality.unanswered() > 0)
      return new Status("warn", quality.unanswered() == 1
          ? "1 question went unanswered this week"
          : quality.unanswered() + " questions went unanswered this week",
          "The report shows which topics your sources do not cover.", "Open the report",
          base + "/evaluation/report");
    if (memory)
      return new Status("good", "Your memory is ready",
          count + (count == 1 ? " entry is" : " entries are") + " searchable.", "Browse memory", base + "/memory");
    return new Status("good", "Your context is ready",
        count + (count == 1 ? " document is" : " documents are") + " searchable.",
        "Ask a question", base + "/chat");
  }

  private List<SourceGroup> groups(UUID crateId, List<SourceService.SourceSummary> summaries) {
    Map<ConnectorType, List<SourceService.SourceSummary>> byType = new EnumMap<>(ConnectorType.class);
    for (var summary : summaries)
      byType.computeIfAbsent(summary.source().getConnectorType(), key -> new ArrayList<>()).add(summary);
    return byType.entrySet().stream().map(entry -> {
      var values = entry.getValue();
      var latest = values.stream().map(SourceService.SourceSummary::latestRun).filter(Objects::nonNull)
          .toList();
      long failed = latest.stream().filter(run -> run.getStatus() == RunStatus.FAILED).count();
      long running = latest.stream()
          .filter(run -> run.getStatus() == RunStatus.RUNNING || run.getStatus() == RunStatus.PAUSED)
          .count();
      String state;
      String tone;
      if (failed > 0) { state = failed == 1 ? "Last run failed" : failed + " failed"; tone = "bad"; }
      else if (running > 0) { state = "Running now"; tone = "busy"; }
      else if (latest.isEmpty()) { state = "Never run"; tone = "idle"; }
      else {
        state = "Read " + WHEN.format(latest.stream().map(IngestionRun::getStartedAt)
            .max(Comparator.naturalOrder()).orElseThrow());
        tone = "good";
      }
      String href = "/crates/" + crateId + "/sources"
          + (values.size() == 1 ? "/" + values.getFirst().source().getId() : "");
      return new SourceGroup(label(entry.getKey()), icon(entry.getKey()), values.size(),
          values.stream().mapToLong(SourceService.SourceSummary::documents).sum(), state, tone, href);
    }).toList();
  }

  private static String label(ConnectorType type) {
    return switch (type) {
      case HTTPS -> "Websites";
      case GIT -> "Git";
      case S3 -> "Object storage";
      case NEXTCLOUD -> "Nextcloud";
      case FEEDBACK -> "Feedback";
      case MEMORY -> "Agent memory";
    };
  }

  private static String icon(ConnectorType type) {
    return switch (type) {
      case HTTPS -> "globe";
      case GIT -> "git-branch";
      case S3 -> "database";
      case NEXTCLOUD -> "cloud";
      case FEEDBACK -> "message-square";
      case MEMORY -> "brain";
    };
  }

  private List<OptionGroup> setup(UUID crateId, boolean memory, RagSettings rag) {
    boolean reranking = false;
    try {
      reranking = providers.effectiveReranking(crateId).enabled();
    } catch (RuntimeException exception) {
      log.warn("Could not read the reranking settings of crate {}", crateId, exception);
    }
    String mode = rag.getRetrievalMode();
    if (memory) return memorySetup(crateId, rag, reranking);
    List<OptionGroup> groups = new ArrayList<>();
    groups.add(new OptionGroup("Indexing", List.of(
          new Option("Context headers", !"off".equals(rag.getContextHeaderVariant())),
          new Option("Propositions", "proposition".equals(rag.getRetrievalStrategy())),
          new Option("Document enrichment", rag.isEnrichmentEnabled()),
          new Option("Captions", rag.isCaptionsEnabled()),
          new Option("Image indexing", rag.isImageIndexingEnabled()),
          new Option("Graph extraction", rag.isGraphExtractionEnabled()))));
    groups.add(new OptionGroup("Retrieval", List.of(
        new Option(mode.substring(0, 1).toUpperCase(Locale.ROOT) + mode.substring(1) + " search", true),
        new Option("Reranking", reranking),
        new Option("LLM reranking", rag.isLlmRerankEnabled()),
        new Option("Query transformation", rag.isQueryTransformationEnabled()),
        new Option("HyDE", rag.isHydeEnabled()),
        new Option("Adaptive", rag.isAdaptiveRetrievalEnabled()),
        new Option("Hierarchical", rag.isHierarchicalEnabled()),
        new Option("Dartboard", rag.isDartboardEnabled()),
        new Option("Graph RAG", rag.isGraphRetrievalEnabled()))));
    groups.add(new OptionGroup("Answers", List.of(
        new Option("Context window", rag.getContextWindow() > 0),
        new Option("Compression", rag.isContextCompressionEnabled()),
        new Option("Grading", rag.isGradingEnabled()),
        new Option("Verification", rag.isAnswerVerificationEnabled()),
        new Option("Inline citations", rag.isInlineCitations()),
        new Option("Feedback", rag.isFeedbackEnabled()))));
    return groups;
  }

  /** A memory crate shows its own settings; the RAG features it does not use are left out. */
  private List<OptionGroup> memorySetup(UUID crateId, RagSettings rag, boolean reranking) {
    var memory = memorySettings.current(crateId);
    String search = rag.getRetrievalMode();
    String recall = switch (memory.getMode()) {
      case "last-k" -> "Last " + memory.getLastK() + " entries";
      case "token-budget" -> "Token window";
      case "full" -> "Full";
      default -> "Best matches";
    };
    return List.of(
        new OptionGroup("Recall", List.of(new Option(recall, true), new Option("Sessions", memory.isSessionsEnabled()),
            new Option("Summary memory", !"smart".equals(memory.getMode()) && summarySettings.current(crateId).isEnabled()))),
        new OptionGroup("Knowledge", List.of(new Option("Name resolution", !"off".equals(memory.getEntitySource())),
            new Option("Facts and conflicts", memory.isFactsEnabled()),
            new Option("Connections, " + memory.getHopDepth() + (memory.getHopDepth() == 1 ? " hop" : " hops"),
                memory.isRelationsEnabled()))),
        new OptionGroup("Search", List.of(
            new Option(search.substring(0, 1).toUpperCase(Locale.ROOT) + search.substring(1) + " search", true),
            new Option("Propositions", "proposition".equals(rag.getRetrievalStrategy())),
            new Option("Reranking", reranking), new Option("LLM reranking", rag.isLlmRerankEnabled()))));
  }

  private tech.wenisch.contextcrate.memory.MemorySettingsService memorySettings;
  private tech.wenisch.contextcrate.memory.MemorySummarySettingsService summarySettings;

  @org.springframework.beans.factory.annotation.Autowired
  void setMemorySettings(tech.wenisch.contextcrate.memory.MemorySettingsService memorySettings,
      tech.wenisch.contextcrate.memory.MemorySummarySettingsService summarySettings) {
    this.memorySettings = memorySettings;
    this.summarySettings = summarySettings;
  }

  private tech.wenisch.contextcrate.embedding.LocalOnnxEmbeddingProvider localEmbeddings;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setLocalEmbeddings(tech.wenisch.contextcrate.embedding.LocalOnnxEmbeddingProvider value) {
    this.localEmbeddings = value;
  }

  private List<Fact> models(UUID crateId) {
    try {
      var answer = providers.effectiveAnswer(crateId);
      var embedding = providers.effectiveEmbedding(crateId);
      String answerModel = answer.enabled() ? providers.publicAnswerModel(crateId) : null;
      String embeddingModel = !embedding.enabled() ? null
          : "local".equals(embedding.provider()) ? embedding.localModelId() : embedding.openaiModel();
      if (embedding.enabled() && "local".equals(embedding.provider()) && localEmbeddings != null
          && !localEmbeddings.installed(embedding))
        embeddingModel += " (not downloaded)";
      return List.of(new Fact("Answer model", blank(answerModel) ? "Not configured" : answerModel),
          new Fact("Embeddings", blank(embeddingModel) ? "Off" : embeddingModel));
    } catch (RuntimeException exception) {
      log.warn("Could not read the model settings of crate {}", crateId, exception);
      return List.of();
    }
  }

  private static boolean blank(String value) { return value == null || value.isBlank(); }

  private Quality quality(UUID crateId, RagSettings rag) {
    boolean enabled = evaluationSettings.view(crateId).enabled();
    var summary = evaluations.summary(crateId, QUALITY_DAYS);
    List<Fact> facts = new ArrayList<>();
    var live = summary.live();
    if (live.cases() > 0) {
      facts.add(new Fact("Answers evaluated", Long.toString(live.cases())));
      add(facts, "Faithfulness", live.faithfulness());
      add(facts, "Answer relevance", live.answerRelevance());
      add(facts, "Context precision", live.precisionAtK());
    }
    var ratings = feedback.recent(crateId, 200).stream().map(AnswerFeedback::getQuality)
        .filter(Objects::nonNull).mapToInt(Short::intValue).summaryStatistics();
    if (ratings.getCount() > 0)
      facts.add(new Fact("Average rating, " + ratings.getCount() + " rated",
          String.format(Locale.ROOT, "%.1f / 5", ratings.getAverage())));
    long unanswered = evaluations.unanswered(crateId,
        Instant.now().minus(QUALITY_DAYS, ChronoUnit.DAYS));
    if (unanswered > 0) facts.add(new Fact("Unanswered", Long.toString(unanswered)));
    return new Quality(enabled, rag.isFeedbackEnabled(), unanswered, facts);
  }

  private static void add(List<Fact> facts, String label, Double score) {
    if (score != null) facts.add(new Fact(label, String.format(Locale.ROOT, "%.2f", score)));
  }
}
