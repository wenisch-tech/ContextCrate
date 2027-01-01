package tech.wenisch.contextcrate.web;

import static tech.wenisch.contextcrate.domain.PipelineTypes.WorkStage;

import java.util.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import tech.wenisch.contextcrate.config.ContextCrateProperties;
import tech.wenisch.contextcrate.domain.CrawlConfiguration;
import tech.wenisch.contextcrate.domain.SharedModel;
import tech.wenisch.contextcrate.domain.PipelineTypes.ExtractionType;
import tech.wenisch.contextcrate.index.SearchIndex;
import tech.wenisch.contextcrate.queue.PipelineQueue;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.service.*;
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;
import tech.wenisch.contextcrate.embedding.LocalOnnxEmbeddingProvider;
import tech.wenisch.contextcrate.reranking.ConfigurableRerankingProvider;
import tech.wenisch.contextcrate.service.ModelDownloadService.Kind;
import tech.wenisch.contextcrate.domain.*;

@Controller
@RequestMapping("/crates/{crateId}")
public class UiController {
  private final SourceService sources;
  private IngestionDeletionService deletion;
  @org.springframework.beans.factory.annotation.Autowired public void setDeletion(IngestionDeletionService deletion) { this.deletion = deletion; }
  private final IngestionService ingestion;
  private final SourceConfigurationCodec sourceCodec;
  private final IngestionConfigurationCodec ingestionCodec;
  private final ContextCrateProperties properties;
  private final PipelineQueue queue;
  private final SearchIndex index;
  private final NormalizedDocumentRepository documents;
  private final DocumentChunkRepository documentChunks;
  private final ExtractionService extraction;
  private final RagSettingsService ragSettings;
  private tech.wenisch.contextcrate.memory.MemorySummarySettingsService memorySummarySettings;
  private tech.wenisch.contextcrate.memory.MemoryService memoryService;
  private tech.wenisch.contextcrate.memory.MemorySettingsService memorySettings;
  @org.springframework.beans.factory.annotation.Autowired
  void setMemory(tech.wenisch.contextcrate.memory.MemorySummarySettingsService summarySettings,
      tech.wenisch.contextcrate.memory.MemoryService memory,
      tech.wenisch.contextcrate.memory.MemorySettingsService memorySettings) {
    this.memorySettings = memorySettings;
    this.memorySummarySettings = summarySettings;
    this.memoryService = memory;
  }
  private final RuntimeProviderSettings providerSettings;
  private final SharedModelService sharedModels;
  private final LocalOnnxEmbeddingProvider localEmbeddings;
  private tech.wenisch.contextcrate.service.ModelDownloadService modelDownloads;
  private tech.wenisch.contextcrate.reranking.LocalOnnxRerankingProvider localReranking;

  @org.springframework.beans.factory.annotation.Autowired
  void setModelDownloads(tech.wenisch.contextcrate.service.ModelDownloadService downloads,
      tech.wenisch.contextcrate.reranking.LocalOnnxRerankingProvider localReranking) {
    this.modelDownloads = downloads;
    this.localReranking = localReranking;
  }
  private final ConfigurableRerankingProvider reranking;
  private final AcquisitionRecordRepository acquisitionRecords;
  private final SourceItemRepository sourceItems;
  private final CrateService crates;
  private final CrateAccessService access;
  private final IndexRebuildService rebuild;
  private final DocumentIndexRecoveryService indexRecovery;
  private final PipelineWorkItemRepository pipelineWork;
  private final DocumentDiffService documentDiffs;
  private final ChunkPropositionRepository chunkPropositions;
  private final ApiKeyService apiKeys;
  private final CrateLiveViewService liveView;

  public UiController(
      SourceService sources,
      IngestionService ingestion,
      SourceConfigurationCodec sourceCodec,
      IngestionConfigurationCodec ingestionCodec,
      ContextCrateProperties properties,
      PipelineQueue queue,
      SearchIndex index,
      NormalizedDocumentRepository documents,
      DocumentChunkRepository documentChunks,
      ExtractionService extraction,
      RagSettingsService ragSettings,
      RuntimeProviderSettings providerSettings,
      LocalOnnxEmbeddingProvider localEmbeddings,
      ConfigurableRerankingProvider reranking,
      AcquisitionRecordRepository acquisitionRecords,
      SourceItemRepository sourceItems, CrateService crates, CrateAccessService access,
      IndexRebuildService rebuild, DocumentIndexRecoveryService indexRecovery,
      PipelineWorkItemRepository pipelineWork, DocumentDiffService documentDiffs,
      ChunkPropositionRepository chunkPropositions, ApiKeyService apiKeys,
      CrateLiveViewService liveView, SharedModelService sharedModels) {
    this.sharedModels = sharedModels;
    this.sources = sources;
    this.ingestion = ingestion;
    this.sourceCodec = sourceCodec;
    this.ingestionCodec = ingestionCodec;
    this.properties = properties;
    this.queue = queue;
    this.index = index;
    this.documents = documents;
    this.documentChunks = documentChunks;
    this.extraction = extraction;
    this.ragSettings = ragSettings;
    this.providerSettings = providerSettings;
    this.localEmbeddings = localEmbeddings;
    this.reranking = reranking;
    this.acquisitionRecords = acquisitionRecords;
    this.sourceItems = sourceItems;
    this.crates = crates;
    this.access = access;
    this.rebuild = rebuild;
    this.indexRecovery = indexRecovery;
    this.pipelineWork = pipelineWork;
    this.documentDiffs = documentDiffs;
    this.chunkPropositions = chunkPropositions;
    this.apiKeys = apiKeys;
    this.liveView = liveView;
  }

  @ModelAttribute
  void crate(@PathVariable UUID crateId, Model model) {
    model.addAttribute("crate", crates.require(crateId, CrateMember.Role.VIEWER));
    model.addAttribute("crateRole", access.require(crateId, CrateMember.Role.VIEWER));
    model.addAttribute("crates", crates.accessible());
    model.addAttribute("adminElevation", access.activeElevation(crateId).orElse(null));
    model.addAttribute("isAdmin", access.isAdmin());
    model.addAttribute("currentUser", access.currentUser());
  }

  private tech.wenisch.contextcrate.service.CrateDashboardService dashboardSummary;

  @org.springframework.beans.factory.annotation.Autowired
  void setDashboardSummary(tech.wenisch.contextcrate.service.CrateDashboardService value) {
    this.dashboardSummary = value;
  }

  private tech.wenisch.contextcrate.mcp.McpMemoryToolCatalog memoryTools;

  @org.springframework.beans.factory.annotation.Autowired
  void setMemoryTools(tech.wenisch.contextcrate.mcp.McpMemoryToolCatalog value) {
    this.memoryTools = value;
  }

  /** The address an agent connects to, as the visitor reaches this server (forwarded headers are applied). */
  private static void memoryAddress(UUID crateId, Model model) {
    var base = org.springframework.web.servlet.support.ServletUriComponentsBuilder.fromCurrentContextPath();
    model.addAttribute("memoryUrl", base.cloneBuilder().path("/api/v1/crates/{id}/memory/mcp").buildAndExpand(crateId).toUriString());
    model.addAttribute("serverOrigin", base.replacePath(null).build().toUriString());
  }

  @GetMapping("/memory/connect")
  String memoryConnect(@PathVariable UUID crateId, Model model) {
    access.require(crateId, CrateMember.Role.VIEWER);
    ((tech.wenisch.contextcrate.domain.Crate) model.getAttribute("crate")).requireMemory();
    memoryAddress(crateId, model);
    model.addAttribute("instructions", memoryTools.instructions());
    return "memory-connect";
  }

  @GetMapping({"", "/"})
  String dashboard(@PathVariable UUID crateId, Model model) {
    memoryAddress(crateId, model);
    model.addAttribute("properties", properties);
    model.addAttribute("liveSnapshot", liveView.snapshot(crateId, null));
    model.addAttribute("overview", dashboardSummary.overview(
        (tech.wenisch.contextcrate.domain.Crate) model.getAttribute("crate"),
        (CrateMember.Role) model.getAttribute("crateRole")));
    return "dashboard";
  }

  @GetMapping("/chat")
  String chat() {
    return "chat";
  }

  @GetMapping("/sources")
  String sourceList(@PathVariable UUID crateId, Model model) {
    model.addAttribute("sourceSummaries", sources.summaries(crateId));
    model.addAttribute("sourceCodec", sourceCodec);
    return "sources";
  }

  @GetMapping("/sources/new")
  String newSource(@PathVariable UUID crateId, Model model) {
    model.addAttribute("connectorTypes", java.util.Arrays.stream(ConnectorType.values()).filter(t -> !t.internal() && allowed(crateId).allowsConnector(t)).toList());
    return "source-form";
  }

  @PostMapping("/sources")
  String createSource(@PathVariable UUID crateId, @RequestParam String name,
      @RequestParam(defaultValue = "") String description,
      @RequestParam ConnectorType connectorType, @RequestParam(defaultValue = "") String endpoint,
      @RequestParam(defaultValue = "") String s3Endpoint, @RequestParam(defaultValue = "") String s3Region,
      @RequestParam(defaultValue = "") String s3Bucket, @RequestParam(defaultValue = "") String s3Prefix,
      @RequestParam(defaultValue = "false") boolean s3PathStyle,
      @RequestParam(defaultValue = "") String ncUrl, @RequestParam(defaultValue = "") String ncUsername,
      @RequestParam(defaultValue = "") String ncPassword, @RequestParam(defaultValue = "") String ncFolder,
      @RequestParam(defaultValue = "false") boolean ncTrustAll) {
    access.requireMutable(crateId,CrateMember.Role.EDITOR);
    SourceConfiguration config = sourceConfiguration(connectorType, endpoint,
        new SourceConfiguration.ObjectStorage(s3Endpoint, s3Region, s3Bucket, s3Prefix, s3PathStyle),
        new SourceConfiguration.Nextcloud(ncUrl, ncUsername, ncPassword, ncFolder, ncTrustAll));
    Source source = sources.create(crateId, name, description, connectorType, config);
    return "redirect:/crates/" + crateId + "/sources/" + source.getId();
  }

  private static SourceConfiguration sourceConfiguration(ConnectorType type, String url,
      SourceConfiguration.ObjectStorage bucket, SourceConfiguration.Nextcloud nextcloud) {
    return switch (type) {
      case GIT -> SourceConfiguration.git(url);
      case S3 -> SourceConfiguration.s3(bucket);
      case NEXTCLOUD -> SourceConfiguration.nextcloud(nextcloud);
      default -> SourceConfiguration.https(url);
    };
  }

  @GetMapping("/sources/{sourceId}")
  String sourceDetails(@PathVariable UUID crateId, @PathVariable UUID sourceId, Model model) {
    Source source = sources.require(crateId, sourceId);
    model.addAttribute("source", source);
    model.addAttribute("sourceConfig", sourceCodec.read(source.getConfigurationJson(),
        source.getConnectorType()).withoutSecrets());
    var jobs = ingestion.jobs(crateId, sourceId);
    model.addAttribute("jobs", jobs);
    model.addAttribute("latestRuns", ingestion.latestRunsByJob(crateId, jobs));
    model.addAttribute("ingestionCodec", ingestionCodec);
    return "source-details";
  }

  @GetMapping("/sources/{sourceId}/edit")
  String editSource(@PathVariable UUID crateId, @PathVariable UUID sourceId, Model model) {
    Source source = sources.require(crateId, sourceId);
    model.addAttribute("source", source);
    model.addAttribute("config", sourceCodec.read(source.getConfigurationJson(),
        source.getConnectorType()).withoutSecrets());
    model.addAttribute("connectorTypes", java.util.Arrays.stream(ConnectorType.values()).filter(t -> !t.internal()).toList());
    return "source-form";
  }

  @PostMapping("/sources/{sourceId}/update")
  String updateSource(@PathVariable UUID crateId, @PathVariable UUID sourceId,
      @RequestParam String name, @RequestParam(defaultValue = "") String description,
      @RequestParam(defaultValue = "") String endpoint,
      @RequestParam(defaultValue = "") String s3Endpoint, @RequestParam(defaultValue = "") String s3Region,
      @RequestParam(defaultValue = "") String s3Bucket, @RequestParam(defaultValue = "") String s3Prefix,
      @RequestParam(defaultValue = "false") boolean s3PathStyle,
      @RequestParam(defaultValue = "") String ncUrl, @RequestParam(defaultValue = "") String ncUsername,
      @RequestParam(defaultValue = "") String ncPassword, @RequestParam(defaultValue = "") String ncFolder,
      @RequestParam(defaultValue = "false") boolean ncTrustAll) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    Source source = sources.require(crateId, sourceId);
    SourceConfiguration config = sourceConfiguration(source.getConnectorType(), endpoint,
        new SourceConfiguration.ObjectStorage(s3Endpoint, s3Region, s3Bucket, s3Prefix, s3PathStyle),
        new SourceConfiguration.Nextcloud(ncUrl, ncUsername, ncPassword, ncFolder, ncTrustAll));
    sources.update(crateId, sourceId, name, description, config, source.isEnabled());
    return "redirect:/crates/" + crateId + "/sources/" + sourceId;
  }

  @GetMapping("/sources/{sourceId}/ingestion-jobs/new")
  String newIngestionJob(@PathVariable UUID crateId, @PathVariable UUID sourceId, Model model) {
    Source source = sources.require(crateId, sourceId);
    model.addAttribute("source", source);
    model.addAttribute("sourceConfig", sourceCodec.read(source.getConfigurationJson(),
        source.getConnectorType()));
    model.addAttribute("imagesEnabled", ragSettings.current(crateId).isImageIndexingEnabled());
    return "ingestion-job-form";
  }

  @GetMapping("/sources/{sourceId}/ingestion-jobs/{jobId}/edit")
  String editIngestionJob(@PathVariable UUID crateId, @PathVariable UUID sourceId,
      @PathVariable UUID jobId, Model model) {
    Source source = sources.require(crateId, sourceId);
    IngestionJob job = ingestion.requireJob(crateId, sourceId, jobId);
    model.addAttribute("source", source);
    model.addAttribute("sourceConfig", sourceCodec.read(source.getConfigurationJson(),
        source.getConnectorType()));
    model.addAttribute("job", job);
    model.addAttribute("config", ingestionCodec.read(job.getConfigurationJson(),
        source.getConnectorType()));
    model.addAttribute("imagesEnabled", ragSettings.current(crateId).isImageIndexingEnabled());
    return "ingestion-job-form";
  }

  @PostMapping("/sources/{sourceId}/ingestion-jobs")
  String createIngestionJob(@PathVariable UUID crateId, @PathVariable UUID sourceId,
      @RequestParam(required = false) List<String> includedTypes,
      @RequestParam(defaultValue = "false") boolean typesShown,
      @RequestParam String name, @RequestParam(defaultValue = "") String seedUrl,
      @RequestParam(defaultValue = "") String allowedHost,
      @RequestParam(defaultValue = "") String ref,
      @RequestParam(defaultValue = "") String gitUsername,
      @RequestParam(defaultValue = "") String gitToken,
      @RequestParam(defaultValue = "") String s3AccessKey,
      @RequestParam(defaultValue = "") String s3SecretKey,
      @RequestParam(defaultValue = "**") String includePatterns,
      @RequestParam(defaultValue = "") String excludePatterns,
      @RequestParam(defaultValue = "3") int maxDepth,
      @RequestParam(defaultValue = "1000") int maxPages,
      @RequestParam(defaultValue = "10000") int maxFiles,
      @RequestParam(defaultValue = "1048576") long maxFileBytes,
      @RequestParam(defaultValue = "1000") int chunkSize,
      @RequestParam(defaultValue = "200") int chunkOverlap,
      @RequestParam(defaultValue = "false") boolean semanticChunking,
      @RequestParam(defaultValue = "percentile") String breakpointMethod,
      @RequestParam(defaultValue = "0") double breakpointValue,
      @RequestParam(defaultValue = "100") int semanticMinChars,
      @RequestParam(defaultValue = "") String includeUrlPatterns,
      @RequestParam(defaultValue = "") String excludeUrlPatterns,
      @RequestParam(defaultValue = "false") boolean allowSubdomains,
      @RequestParam(defaultValue = "true") boolean discoverSitemaps,
      @RequestParam(defaultValue = "ContextCrateBot/0.1") String userAgent,
      @RequestParam(defaultValue = "") String contact,
      @RequestParam(defaultValue = "true") boolean honorRobots,
      @RequestParam(defaultValue = "1") int perHostConcurrency,
      @RequestParam(defaultValue = "1000") long minimumDelayMillis,
      @RequestParam(defaultValue = "15000") int timeoutMillis,
      @RequestParam(defaultValue = "3") int maxAttempts,
      @RequestParam(defaultValue = "1000") long initialBackoffMillis,
      @RequestParam(defaultValue = "10000000") long maxBodyBytes,
      @RequestParam(defaultValue = "true") boolean deduplicateContent,
      @RequestParam(defaultValue = "AUTO") CrawlConfiguration.RenderMode renderMode,
      @RequestParam(defaultValue = "false") boolean trustAllCertificates,
      @RequestParam(defaultValue = "30") int rawRetentionDays,
      @RequestParam(defaultValue = "") String contentSelector,
      @RequestParam(defaultValue = "script,style,nav,footer,aside") String removeSelectors,
      @RequestParam(defaultValue = "default") String logicalIndex,
      @RequestParam(defaultValue = "NONE") CrawlConfiguration.AuthMethod authMethod,
      @RequestParam(defaultValue = "") String loginPageUrl,
      @RequestParam(defaultValue = "") String username,
      @RequestParam(defaultValue = "") String password,
      @RequestParam(defaultValue = "username") String usernameField,
      @RequestParam(defaultValue = "password") String passwordField,
      @RequestParam(defaultValue = "button[type='submit'], input[type='submit']") String submitSelector,
      @RequestParam(defaultValue = "") String successUrlPattern,
      @RequestParam(defaultValue = "") String successContentPattern,
      @RequestParam(defaultValue = "false") boolean directLogin,
      @RequestParam(defaultValue = "") String authServerUrl,
      @RequestParam(defaultValue = "") String clientId,
      @RequestParam(defaultValue = "") String clientSecret,
      @RequestParam(defaultValue = "") String realm,
      @RequestParam(defaultValue = "SCHEDULED") IngestionJobMode mode,
      @RequestParam(defaultValue = "") String cronExpression) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    Source source = sources.require(crateId, sourceId);
    ingestion.create(crateId, sourceId, name, formConfiguration(source, seedUrl, allowedHost, ref,
        gitUsername, gitToken, s3AccessKey, s3SecretKey,
        includePatterns, excludePatterns, maxDepth, maxPages, maxFiles, maxFileBytes,
        chunkSize, chunkOverlap,
        semanticChunking, breakpointMethod, breakpointValue, semanticMinChars, includeUrlPatterns, excludeUrlPatterns, allowSubdomains,
        discoverSitemaps, userAgent, contact, honorRobots, perHostConcurrency,
        minimumDelayMillis, timeoutMillis, maxAttempts, initialBackoffMillis, maxBodyBytes,
        deduplicateContent, renderMode, trustAllCertificates, rawRetentionDays, contentSelector,
        removeSelectors, logicalIndex, authMethod, loginPageUrl, username, password, usernameField,
        passwordField, submitSelector, successUrlPattern, successContentPattern, directLogin,
        authServerUrl, clientId, clientSecret, realm).withExcludedTypes(excludedTypes(typesShown, includedTypes)), mode, cronExpression);
    return "redirect:/crates/" + crateId + "/sources/" + sourceId;
  }

  @PostMapping("/sources/{sourceId}/ingestion-jobs/{jobId}/update")
  String updateIngestionJob(@PathVariable UUID crateId, @PathVariable UUID sourceId,
      @PathVariable UUID jobId, @RequestParam(required = false) List<String> includedTypes,
      @RequestParam(defaultValue = "false") boolean typesShown,
      @RequestParam String name,
      @RequestParam(defaultValue = "") String seedUrl,
      @RequestParam(defaultValue = "") String allowedHost,
      @RequestParam(defaultValue = "") String ref,
      @RequestParam(defaultValue = "") String gitUsername,
      @RequestParam(defaultValue = "") String gitToken,
      @RequestParam(defaultValue = "") String s3AccessKey,
      @RequestParam(defaultValue = "") String s3SecretKey,
      @RequestParam(defaultValue = "**") String includePatterns,
      @RequestParam(defaultValue = "") String excludePatterns,
      @RequestParam(defaultValue = "3") int maxDepth,
      @RequestParam(defaultValue = "1000") int maxPages,
      @RequestParam(defaultValue = "10000") int maxFiles,
      @RequestParam(defaultValue = "1048576") long maxFileBytes,
      @RequestParam(defaultValue = "1000") int chunkSize,
      @RequestParam(defaultValue = "200") int chunkOverlap,
      @RequestParam(defaultValue = "false") boolean semanticChunking,
      @RequestParam(defaultValue = "percentile") String breakpointMethod,
      @RequestParam(defaultValue = "0") double breakpointValue,
      @RequestParam(defaultValue = "100") int semanticMinChars,
      @RequestParam(defaultValue = "") String includeUrlPatterns,
      @RequestParam(defaultValue = "") String excludeUrlPatterns,
      @RequestParam(defaultValue = "false") boolean allowSubdomains,
      @RequestParam(defaultValue = "true") boolean discoverSitemaps,
      @RequestParam(defaultValue = "ContextCrateBot/0.1") String userAgent,
      @RequestParam(defaultValue = "") String contact,
      @RequestParam(defaultValue = "true") boolean honorRobots,
      @RequestParam(defaultValue = "1") int perHostConcurrency,
      @RequestParam(defaultValue = "1000") long minimumDelayMillis,
      @RequestParam(defaultValue = "15000") int timeoutMillis,
      @RequestParam(defaultValue = "3") int maxAttempts,
      @RequestParam(defaultValue = "1000") long initialBackoffMillis,
      @RequestParam(defaultValue = "10000000") long maxBodyBytes,
      @RequestParam(defaultValue = "true") boolean deduplicateContent,
      @RequestParam(defaultValue = "AUTO") CrawlConfiguration.RenderMode renderMode,
      @RequestParam(defaultValue = "false") boolean trustAllCertificates,
      @RequestParam(defaultValue = "30") int rawRetentionDays,
      @RequestParam(defaultValue = "") String contentSelector,
      @RequestParam(defaultValue = "script,style,nav,footer,aside") String removeSelectors,
      @RequestParam(defaultValue = "default") String logicalIndex,
      @RequestParam(defaultValue = "NONE") CrawlConfiguration.AuthMethod authMethod,
      @RequestParam(defaultValue = "") String loginPageUrl,
      @RequestParam(defaultValue = "") String username,
      @RequestParam(defaultValue = "") String password,
      @RequestParam(defaultValue = "username") String usernameField,
      @RequestParam(defaultValue = "password") String passwordField,
      @RequestParam(defaultValue = "button[type='submit'], input[type='submit']") String submitSelector,
      @RequestParam(defaultValue = "") String successUrlPattern,
      @RequestParam(defaultValue = "") String successContentPattern,
      @RequestParam(defaultValue = "false") boolean directLogin,
      @RequestParam(defaultValue = "") String authServerUrl,
      @RequestParam(defaultValue = "") String clientId,
      @RequestParam(defaultValue = "") String clientSecret,
      @RequestParam(defaultValue = "") String realm,
      @RequestParam(defaultValue = "MANUAL") IngestionJobMode mode,
      @RequestParam(defaultValue = "") String cronExpression) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    Source source = sources.require(crateId, sourceId);
    IngestionJob job = ingestion.requireJob(crateId, sourceId, jobId);
    ingestion.update(crateId, sourceId, jobId, name,
        formConfiguration(source, seedUrl, allowedHost, ref, gitUsername, gitToken, s3AccessKey, s3SecretKey,
            includePatterns, excludePatterns,
            maxDepth, maxPages, maxFiles, maxFileBytes, chunkSize, chunkOverlap,
        semanticChunking, breakpointMethod, breakpointValue, semanticMinChars,
            includeUrlPatterns, excludeUrlPatterns, allowSubdomains, discoverSitemaps, userAgent,
            contact, honorRobots, perHostConcurrency, minimumDelayMillis, timeoutMillis,
            maxAttempts, initialBackoffMillis, maxBodyBytes, deduplicateContent, renderMode,
            trustAllCertificates, rawRetentionDays, contentSelector, removeSelectors, logicalIndex,
            authMethod, loginPageUrl, username, password, usernameField, passwordField,
            submitSelector, successUrlPattern, successContentPattern, directLogin, authServerUrl,
            clientId, clientSecret, realm).withExcludedTypes(excludedTypes(typesShown, includedTypes)),
        job.isEnabled(), mode, cronExpression);
    return "redirect:/crates/" + crateId + "/sources/" + sourceId;
  }

  @PostMapping("/sources/{sourceId}/ingestion-jobs/{jobId}/pause")
  String pauseJob(@PathVariable UUID crateId, @PathVariable UUID sourceId, @PathVariable UUID jobId) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    ingestion.setEnabled(crateId, sourceId, jobId, false);
    return "redirect:/crates/" + crateId + "/sources/" + sourceId;
  }

  @PostMapping("/sources/{sourceId}/ingestion-jobs/{jobId}/resume")
  String resumeJob(@PathVariable UUID crateId, @PathVariable UUID sourceId, @PathVariable UUID jobId) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    ingestion.setEnabled(crateId, sourceId, jobId, true);
    return "redirect:/crates/" + crateId + "/sources/" + sourceId;
  }

  @PostMapping("/sources/{sourceId}/ingestion-jobs/{jobId}/delete")
  String deleteJob(@PathVariable UUID crateId, @PathVariable UUID sourceId, @PathVariable UUID jobId) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    deletion.deleteJob(crateId, sourceId, jobId);
    return "redirect:/crates/" + crateId + "/sources/" + sourceId;
  }

  @PostMapping("/sources/{sourceId}/pause")
  String pauseSource(@PathVariable UUID crateId, @PathVariable UUID sourceId) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    sources.setEnabled(crateId, sourceId, false);
    return "redirect:/crates/" + crateId + "/sources/" + sourceId;
  }

  @PostMapping("/sources/{sourceId}/resume")
  String resumeSource(@PathVariable UUID crateId, @PathVariable UUID sourceId) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    sources.setEnabled(crateId, sourceId, true);
    return "redirect:/crates/" + crateId + "/sources/" + sourceId;
  }

  @PostMapping("/sources/{sourceId}/delete")
  String deleteSource(@PathVariable UUID crateId, @PathVariable UUID sourceId) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    deletion.deleteSource(crateId, sourceId);
    return "redirect:/crates/" + crateId + "/sources";
  }

  @PostMapping("/sources/{sourceId}/ingestion-jobs/{jobId}/start")
  String start(@PathVariable UUID crateId, @PathVariable UUID sourceId,
      @PathVariable UUID jobId) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    ingestion.start(crateId, sourceId, jobId);
    return "redirect:/crates/" + crateId;
  }

  @PostMapping("/runs/{id}/{action:pause|resume|cancel}")
  String runAction(@PathVariable UUID crateId, @PathVariable UUID id,
      @PathVariable String action) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    ingestion.status(crateId, id, switch (action) {
      case "pause" -> tech.wenisch.contextcrate.domain.PipelineTypes.RunStatus.PAUSED;
      case "resume" -> tech.wenisch.contextcrate.domain.PipelineTypes.RunStatus.RUNNING;
      default -> tech.wenisch.contextcrate.domain.PipelineTypes.RunStatus.CANCELLED;
    });
    return "redirect:/crates/" + crateId + "/runs/" + id;
  }

  @GetMapping("/runs/{id}")
  String runDetails(@PathVariable UUID crateId,@PathVariable UUID id, Model model) throws Exception {
    var run = ingestion.requireRun(crateId,id);
    var job = ingestion.requireJob(crateId,run.getIngestionJobId());
    var source = sources.require(crateId,run.getSourceId());
    var config = ingestionCodec.read(run.getJobConfigurationJson(), source.getConnectorType());

    model.addAttribute("run", run);
    model.addAttribute("job", job);
    model.addAttribute("source", source);
    model.addAttribute("config", config);

    model.addAttribute("fetches", acquisitionRecords.findTop100ByRunIdOrderByFetchedAtDesc(id));
    model.addAttribute("frontierTotal", sourceItems.countByRunId(id));
    model.addAttribute(
        "frontierFetched",
        sourceItems.countByRunIdAndStatus(
            id, tech.wenisch.contextcrate.domain.PipelineTypes.FrontierStatus.FETCHED));
    model.addAttribute(
        "frontierFailed",
        sourceItems.countByRunIdAndStatus(
            id, tech.wenisch.contextcrate.domain.PipelineTypes.FrontierStatus.FAILED));
    var work = pipelineWork.findTop100ByCorrelationIdOrderByUpdatedAtDesc(id);
    model.addAttribute("pipelineWork", work);
    model.addAttribute("stages", RunPresentation.stages(work));
    model.addAttribute("stageLabels", RunPresentation.stageLabels());
    model.addAttribute("statusLabels", RunPresentation.statusLabels());
    model.addAttribute("failure", run.getFailureReason() != null ? run.getFailureReason() : RunPresentation.failure(work));
    model.addAttribute("duration", RunPresentation.duration(run.getStartedAt(), run.getFinishedAt()));
    model.addAttribute("liveSnapshot", liveView.snapshot(crateId, id));

    return "run-details";
  }

  private static IngestionConfiguration formConfiguration(Source source, String seedUrl,
      String allowedHost, String ref, String gitUsername, String gitToken,
      String s3AccessKey, String s3SecretKey, String includePatterns, String excludePatterns,
      int maxDepth, int maxPages, int maxFiles, long maxFileBytes, int chunkSize,
      int chunkOverlap, boolean semanticChunking, String breakpointMethod, double breakpointValue,
      int semanticMinChars, String includeUrlPatterns, String excludeUrlPatterns,
      boolean allowSubdomains, boolean discoverSitemaps, String userAgent, String contact,
      boolean honorRobots, int perHostConcurrency, long minimumDelayMillis, int timeoutMillis,
      int maxAttempts, long initialBackoffMillis, long maxBodyBytes, boolean deduplicateContent,
      CrawlConfiguration.RenderMode renderMode, boolean trustAllCertificates, int rawRetentionDays,
      String contentSelector, String removeSelectors, String logicalIndex,
      CrawlConfiguration.AuthMethod authMethod, String loginPageUrl, String username,
      String password, String usernameField, String passwordField, String submitSelector,
      String successUrlPattern, String successContentPattern, boolean directLogin,
      String authServerUrl, String clientId, String clientSecret, String realm) {
    CrawlConfiguration.Output output = new CrawlConfiguration.Output(
        rawRetentionDays, contentSelector, csv(removeSelectors), chunkSize, chunkOverlap, logicalIndex,
        new CrawlConfiguration.SemanticChunking(semanticChunking, breakpointMethod, breakpointValue,
            semanticMinChars));
    if (source.getConnectorType() == ConnectorType.GIT)
      return IngestionConfiguration.git(new IngestionConfiguration.Git(ref, blankToNull(gitUsername),
          blankToNull(gitToken), csv(includePatterns), csv(excludePatterns), maxFiles,
          maxFileBytes, output, trustAllCertificates));
    if (source.getConnectorType() == ConnectorType.S3)
      return IngestionConfiguration.s3(new IngestionConfiguration.ObjectStorage(s3AccessKey, s3SecretKey,
          csv(includePatterns), csv(excludePatterns), maxFiles, maxFileBytes, output, trustAllCertificates));
    if (source.getConnectorType() == ConnectorType.NEXTCLOUD)
      return IngestionConfiguration.nextcloud(new IngestionConfiguration.Nextcloud(
          csv(includePatterns), csv(excludePatterns), maxFiles, maxFileBytes, output));
    CrawlConfiguration.Politeness politeness = new CrawlConfiguration.Politeness(userAgent,
        contact, honorRobots, perHostConcurrency, minimumDelayMillis, timeoutMillis);
    CrawlConfiguration.Reliability reliability = new CrawlConfiguration.Reliability(maxAttempts,
        initialBackoffMillis, maxBodyBytes, deduplicateContent, renderMode, trustAllCertificates);
    CrawlConfiguration.LoginConfiguration login = new CrawlConfiguration.LoginConfiguration(
        blankToNull(loginPageUrl), blankToNull(username), blankToNull(password), usernameField,
        passwordField, submitSelector, new CrawlConfiguration.SuccessDetection(
            blankToNull(successUrlPattern), blankToNull(successContentPattern)), directLogin,
        blankToNull(authServerUrl), blankToNull(clientId), blankToNull(clientSecret),
        blankToNull(realm), authMethod);
    return IngestionConfiguration.web(new CrawlConfiguration(
        new CrawlConfiguration.Scope(seedUrl, new java.util.LinkedHashSet<>(csv(allowedHost)),
            csv(includeUrlPatterns), csv(excludeUrlPatterns), maxDepth, maxPages,
            allowSubdomains, discoverSitemaps), politeness, reliability, output, login));
  }

  /** The form sends the types that are on; a request without the choice leaves nothing out. */
  private static List<FileType> excludedTypes(boolean shown, List<String> included) {
    if (!shown) return List.of();
    return Arrays.stream(FileType.values())
        .filter(type -> included == null || !included.contains(type.name())).toList();
  }

  private static List<String> csv(String value) {
    return value == null || value.isBlank() ? List.of()
        : Arrays.stream(value.split(",")).map(String::trim).filter(v -> !v.isBlank()).toList();
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  private tech.wenisch.contextcrate.role.UsageGuard usage;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setUsage(tech.wenisch.contextcrate.role.UsageGuard usage) { this.usage = usage; }

  /** What the role of the user responsible for the crate allows. */
  private tech.wenisch.contextcrate.role.EffectivePermissions allowed(UUID crateId) {
    var allowed = crates.cratePermissions(crateId);
    return allowed == null ? tech.wenisch.contextcrate.role.EffectivePermissions.UNRESTRICTED : allowed;
  }

  @GetMapping("/documents")
  String docs(@PathVariable UUID crateId, @RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "") String contentQ,
      @RequestParam(required = false) UUID sourceId,
      @RequestParam(defaultValue = "created") String sort,
      @RequestParam(defaultValue = "desc") String direction,
      @RequestParam(defaultValue = "0") int page, Model model) throws Exception {
    var requestedSort = DocumentSort.from(sort);
    var requestedDirection = "asc".equalsIgnoreCase(direction)
        ? org.springframework.data.domain.Sort.Direction.ASC
        : org.springframework.data.domain.Sort.Direction.DESC;
    var filteredSource = sourceId == null ? null : sources.require(crateId, sourceId);
    var values = documents.findCurrentPage(crateId, q, sourceId, requestedSort, requestedDirection,
        PageRequest.of(Math.max(0, page), 50));
    model.addAttribute("documentPage", values);
    model.addAttribute("query", q);
    model.addAttribute("contentQuery", contentQ);
    model.addAttribute("sourceId", sourceId);
    model.addAttribute("filteredSource", filteredSource);
    var availableSources = sources.list(crateId);
    model.addAttribute("availableSources", availableSources);
    model.addAttribute("sourceNames", availableSources.stream()
        .collect(java.util.stream.Collectors.toMap(Source::getId, Source::getName)));
    SearchIndex.SearchResults found = null;
    if (!contentQ.isBlank()) try (var ticket = tech.wenisch.contextcrate.role.UsageGuard.open(usage, crateId)) {
      found = index.search(new SearchIndex.SearchRequest(crateId, contentQ, 20, null, null, null));
    }
    model.addAttribute("searchResults", found);
    model.addAttribute("sort", requestedSort.name().toLowerCase(Locale.ROOT));
    model.addAttribute("direction", requestedDirection.name().toLowerCase(Locale.ROOT));
    model.addAttribute("nextDirections", java.util.Map.of(
        "title", nextDirection(requestedSort, requestedDirection, DocumentSort.TITLE),
        "uri", nextDirection(requestedSort, requestedDirection, DocumentSort.URI),
        "chunks", nextDirection(requestedSort, requestedDirection, DocumentSort.CHUNKS),
        "indexed", nextDirection(requestedSort, requestedDirection, DocumentSort.INDEXED)));
    model.addAttribute("unindexedCount",
        documents.countByCrateIdAndCurrentVersionTrueAndIndexedFalse(crateId));
    return "documents";
  }

  private tech.wenisch.contextcrate.repository.DocumentImageRepository documentImages;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setDocumentImages(tech.wenisch.contextcrate.repository.DocumentImageRepository repository) {
    this.documentImages = repository;
  }

  /** One line about semantic chunking from the document metadata, or null for standard chunking. */
  private static String semanticInfo(String metadataJson) {
    try {
      var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(metadataJson).path("semantic");
      if (!node.isObject()) return null;
      if (!node.path("applied").asBoolean(false))
        return "Semantic chunking was requested but not applied (" + node.path("fallback").asText("unknown")
            + "); the document was chunked by size.";
      return "Chunked semantically (" + node.path("method").asText() + ", threshold "
          + node.path("threshold").asText() + ", " + node.path("sentences").asInt() + " sentences, "
          + node.path("breakpoints").asInt() + " breakpoints).";
    } catch (Exception e) {
      return null;
    }
  }

  private tech.wenisch.contextcrate.service.SystemPromptService systemPromptService;
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setSystemPromptService(tech.wenisch.contextcrate.service.SystemPromptService service) { this.systemPromptService = service; }
  private tech.wenisch.contextcrate.service.CrateBackendService backendService;
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setBackendService(tech.wenisch.contextcrate.service.CrateBackendService backendService) { this.backendService = backendService; }
  private tech.wenisch.contextcrate.repository.ChunkQuestionRepository chunkQuestions;
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setChunkQuestions(tech.wenisch.contextcrate.repository.ChunkQuestionRepository repository) { this.chunkQuestions = repository; }

  @GetMapping("/documents/{id}")
  String documentDetails(@PathVariable UUID crateId, @PathVariable UUID id, Model model) {
    var document = documents.findByIdAndCrateId(id, crateId).orElseThrow();
    var versions = documents.findByCrateIdAndSourceIdAndIdentityUriOrderByVersionNumberDesc(
        crateId, document.getSourceId(), document.getIdentityUri());
    var previous = new HashMap<UUID, UUID>();
    for (int position = 0; position + 1 < versions.size(); position++)
      previous.put(versions.get(position).getId(), versions.get(position + 1).getId());
    model.addAttribute("document", document);
    model.addAttribute("images", documentImages == null ? java.util.List.of()
        : documentImages.findByDocumentIdAndCrateIdOrderByCreatedAt(id, crateId));
    model.addAttribute("source", sources.require(crateId, document.getSourceId()));
    model.addAttribute("run", ingestion.requireRun(crateId, document.getRunId()));
    model.addAttribute("versions", versions);
    model.addAttribute("previousVersions", previous);
    var chunks=documentChunks.findByDocumentIdAndCrateIdOrderByOrdinal(id,crateId);model.addAttribute("chunks",chunks);var propositionMap=new LinkedHashMap<UUID,List<ChunkProposition>>();for(var chunk:chunks)propositionMap.put(chunk.getId(),chunkPropositions.findByChunkIdOrderByOrdinal(chunk.getId()));model.addAttribute("chunkPropositions",propositionMap);
    model.addAttribute("semanticInfo", semanticInfo(document.getMetadataJson()));
    var questionMap = new LinkedHashMap<UUID, List<String>>();
    if (chunkQuestions != null) for (var chunk : chunks) questionMap.put(chunk.getId(), chunkQuestions.findByChunkIdAndCrateIdOrderByOrdinal(chunk.getId(), crateId).stream().map(q -> q.getQuestion()).toList());
    model.addAttribute("chunkQuestions", questionMap);
    return "document-details";
  }

  @GetMapping("/documents/{id}/versions")
  String documentVersions(@PathVariable UUID crateId, @PathVariable UUID id, Model model) {
    var document = documents.findByIdAndCrateId(id, crateId).orElseThrow();
    model.addAttribute("document", document);
    model.addAttribute("versions", documents.findByCrateIdAndSourceIdAndIdentityUriOrderByVersionNumberDesc(
        crateId, document.getSourceId(), document.getIdentityUri()));
    return "document-versions";
  }

  @GetMapping("/documents/{id}/versions/{previousId}/diff")
  String documentDiff(@PathVariable UUID crateId, @PathVariable UUID id,
      @PathVariable UUID previousId, Model model) {
    var current = documents.findByIdAndCrateId(id, crateId).orElseThrow();
    var previous = documents.findByIdAndCrateId(previousId, crateId).orElseThrow();
    if (!current.getSourceId().equals(previous.getSourceId())
        || !current.getIdentityUri().equals(previous.getIdentityUri())
        || current.getVersionNumber() != previous.getVersionNumber() + 1)
      throw new org.springframework.web.server.ResponseStatusException(
          org.springframework.http.HttpStatus.NOT_FOUND);
    model.addAttribute("document", current);
    model.addAttribute("previous", previous);
    model.addAttribute("diff", documentDiffs.unified(previous, current));
    return "document-diff";
  }

  @PostMapping("/documents/retry-unindexed")
  String retryUnindexedDocuments(@PathVariable UUID crateId,
      @RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "created") String sort,
      @RequestParam(defaultValue = "desc") String direction,
      @RequestParam(required = false) UUID sourceId,
      @RequestParam(defaultValue = "0") int page, RedirectAttributes redirect) {
    access.requireMutable(crateId, CrateMember.Role.EDITOR);
    int queued = indexRecovery.enqueueMissing(crateId);
    redirect.addFlashAttribute("indexRecoveryMessage", queued == 0
        ? "No unindexed documents were found."
        : "Queued " + queued + " document" + (queued == 1 ? "" : "s") + " for indexing recovery.");
    redirect.addAttribute("q", q);
    redirect.addAttribute("sort", sort);
    redirect.addAttribute("direction", direction);
    if (sourceId != null) redirect.addAttribute("sourceId", sourceId);
    redirect.addAttribute("page", Math.max(0, page));
    return "redirect:/crates/" + crateId + "/documents";
  }

  private static String nextDirection(DocumentSort active, org.springframework.data.domain.Sort.Direction direction,
      DocumentSort target) {
    return active == target && direction.isAscending() ? "desc" : "asc";
  }

  @GetMapping("/extractions")
  String extractions(@PathVariable UUID crateId,Model model) {
    model.addAttribute("rules", extraction.rules(crateId));
    model.addAttribute("types", ExtractionType.values());
    model.addAttribute("runs", ingestion.runs(crateId));
    model.addAttribute(
        "results", extraction.search(crateId,null, null, null, null, null, PageRequest.of(0, 50)));
    model.addAttribute("extraction", extraction);
    return "extractions";
  }

  @PostMapping("/extractions/rules")
  String createExtractionRule(
      @PathVariable UUID crateId,@RequestParam String name,
      @RequestParam ExtractionType type,
      @RequestParam(defaultValue = "") String pattern,
      @RequestParam(defaultValue = "false") boolean enabled) {
    access.requireMutable(crateId,CrateMember.Role.EDITOR);
    extraction.createRule(crateId,name, type, pattern, enabled);
    return "redirect:/crates/"+crateId+"/extractions";
  }

  @PostMapping("/extractions/rules/{id}/disable")
  String disableExtractionRule(@PathVariable UUID crateId,@PathVariable UUID id) {
    access.requireMutable(crateId,CrateMember.Role.EDITOR);
    extraction.deleteRule(crateId,id);
    return "redirect:/crates/"+crateId+"/extractions";
  }

  @PostMapping("/extractions/runs/{id}/rebuild")
  String rebuildRunExtractions(@PathVariable UUID crateId,@PathVariable UUID id) {
    access.requireMutable(crateId,CrateMember.Role.EDITOR);ingestion.requireRun(crateId,id);
    extraction.rebuildRun(crateId,id);
    return "redirect:/crates/"+crateId+"/extractions";
  }

  /** One section of a structured memory summary. */
  public record SummarySection(String title, java.util.List<String> items) {}

  static java.util.List<SummarySection> summarySections(String summary) {
    var sections = new java.util.ArrayList<SummarySection>();
    if (summary == null) return sections;
    String title = null;
    java.util.List<String> items = new java.util.ArrayList<>();
    for (String line : summary.split("\\R")) {
      if (line.startsWith("## ")) {
        if (title != null) sections.add(new SummarySection(title, items));
        title = line.substring(3).strip();
        items = new java.util.ArrayList<>();
      } else if (title != null && !line.isBlank()) {
        items.add(line.strip().replaceFirst("^[-*]\\s*", ""));
      }
    }
    if (title != null) sections.add(new SummarySection(title, items));
    return sections;
  }

  @GetMapping("/memory")
  String memory(@PathVariable UUID crateId, @RequestParam(defaultValue = "records") String tab,
      @RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "") String type,
      @RequestParam(defaultValue = "seen") String sort, Model model) {
    access.require(crateId, CrateMember.Role.VIEWER);
    model.addAttribute("tab", java.util.Set.of("records", "questions", "sessions", "structure").contains(tab) ? tab : "records");
    model.addAttribute("q", q);
    model.addAttribute("type", type);
    model.addAttribute("sort", sort);
    model.addAttribute("records", memoryRecords.records(crateId, q, type, sort));
    var types = memoryRecords.types(crateId);
    model.addAttribute("types", types);
    model.addAttribute("structureJson", uiJson.writeValueAsString(types));
    model.addAttribute("usageJson", uiJson.writeValueAsString(memoryRecords.usage(crateId)));
    model.addAttribute("sessions", memoryService.sessions(crateId));
    model.addAttribute("sessionsEnabled", memoryService.sessionsEnabled(crateId));
    model.addAttribute("memoryMode", memoryService.recallMode(crateId));
    model.addAttribute("summaryEnabled", memorySummarySettings.current(crateId).isEnabled());
    model.addAttribute("entities", memoryService.entities(crateId));
    model.addAttribute("pendingEntities", memoryService.pendingEntities(crateId));
    model.addAttribute("conflicts", memoryService.openConflicts(crateId));
    var connections = memoryRecords.predicates(crateId);
    model.addAttribute("predicates", connections.predicates());
    model.addAttribute("predicateQuestions", connections.questions());
    model.addAttribute("predicateTargets", connections.targets());
    return "memory";
  }

  @PostMapping("/memory/entities/{mentionId}")
  String answerEntity(@PathVariable UUID crateId, @PathVariable UUID mentionId,
      @RequestParam(required = false) UUID entityId, @RequestParam(defaultValue = "false") boolean createNew) {
    memoryService.resolveEntity(crateId, mentionId, entityId, createNew);
    return "redirect:/crates/" + crateId + "/memory?tab=questions";
  }

  @GetMapping("/memory/graph")
  String memoryGraph(@PathVariable UUID crateId) {
    access.require(crateId, CrateMember.Role.VIEWER);
    memoryRecords.types(crateId); // Refuses a crate that is not a memory.
    return "memory-graph";
  }

  @PostMapping("/memory/predicate-questions/{questionId}")
  String answerPredicateQuestion(@PathVariable UUID crateId, @PathVariable UUID questionId, @RequestParam String answer) {
    return redirected("/crates/" + crateId + "/memory?tab=questions",
        () -> memoryRecords.answerPredicate(crateId, questionId, answer));
  }

  @PostMapping("/memory/predicates/merge")
  String mergePredicates(@PathVariable UUID crateId, @RequestParam String predicate, @RequestParam String into,
      @RequestParam(defaultValue = "false") boolean inverse) {
    return redirected("/crates/" + crateId + "/memory?tab=structure",
        () -> memoryRecords.mergePredicates(crateId, predicate, into, inverse));
  }

  @PostMapping("/memory/predicates/remove-alias")
  String removePredicateAlias(@PathVariable UUID crateId, @RequestParam String alias) {
    return redirected("/crates/" + crateId + "/memory?tab=structure",
        () -> memoryRecords.removePredicateAlias(crateId, alias));
  }

  @PostMapping("/memory/conflicts/{conflictId}")
  String answerConflict(@PathVariable UUID crateId, @PathVariable UUID conflictId,
      @RequestParam(required = false) UUID currentFactId, @RequestParam(defaultValue = "false") boolean bothTrue) {
    memoryService.resolveConflict(crateId, conflictId, currentFactId, bothTrue);
    return "redirect:/crates/" + crateId + "/memory?tab=questions";
  }

  private tech.wenisch.contextcrate.memory.MemoryRecordService memoryRecords;
  private tech.wenisch.contextcrate.memory.MemoryFactService memoryFacts;
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setMemoryFacts(tech.wenisch.contextcrate.memory.MemoryFactService value) { this.memoryFacts = value; }
  @org.springframework.beans.factory.annotation.Autowired
  void setMemoryRecords(tech.wenisch.contextcrate.memory.MemoryRecordService value) { this.memoryRecords = value; }
  private final tools.jackson.databind.json.JsonMapper uiJson = tools.jackson.databind.json.JsonMapper.builder().build();

  @PostMapping("/memory/structure")
  String saveMemoryStructure(@PathVariable UUID crateId, @RequestParam String structure) {
    return redirected("/crates/" + crateId + "/memory?tab=structure", () -> memoryRecords.saveStructure(crateId,
        java.util.Arrays.asList(uiJson.readValue(structure, tech.wenisch.contextcrate.memory.MemoryStructureService.Type[].class))));
  }

  @PostMapping("/memory/records")
  String addMemoryRecord(@PathVariable UUID crateId, @RequestParam String name, @RequestParam String type) {
    try {
      return "redirect:/crates/" + crateId + "/memory/records/" + memoryRecords.create(crateId, name, type);
    } catch (IllegalArgumentException | IllegalStateException e) {
      return "redirect:/crates/" + crateId + "/memory?tab=records&error=" + URLEncoder.encode(e.getMessage(), StandardCharsets.UTF_8);
    }
  }

  @GetMapping("/memory/records/{recordId}")
  String memoryRecord(@PathVariable UUID crateId, @PathVariable UUID recordId, Model model) {
    access.require(crateId, CrateMember.Role.VIEWER);
    var card = memoryRecords.card(crateId, recordId);
    model.addAttribute("card", card);
    model.addAttribute("types", memoryRecords.types(crateId));
    var labels = new java.util.HashMap<String, String>();
    card.fields().forEach(f -> labels.put(f.field(), f.label()));
    model.addAttribute("fieldLabels", labels);
    model.addAttribute("isUser", "USER".equals(card.record().type()));
    model.addAttribute("relationsEnabled", memorySettings.current(crateId).isRelationsEnabled());
    model.addAttribute("others", memoryRecords.records(crateId, null, null, "name").stream()
        .filter(r -> !r.id().equals(recordId)).toList());
    model.addAttribute("predicateTargets", memoryRecords.predicates(crateId).targets());
    model.addAttribute("conflicts", memoryService.openConflicts(crateId).stream()
        .filter(c -> recordId.equals(c.first().entityId())).toList());
    return "memory-record";
  }

  @PostMapping("/memory/records/{recordId}/{action}")
  String editMemoryRecord(@PathVariable UUID crateId, @PathVariable UUID recordId, @PathVariable String action,
      @RequestParam(defaultValue = "") String name, @RequestParam(defaultValue = "") String type,
      @RequestParam(defaultValue = "") String alias, @RequestParam(defaultValue = "") String field,
      @RequestParam(defaultValue = "") String value, @RequestParam(defaultValue = "") String statement,
      @RequestParam(required = false) UUID factId, @RequestParam(defaultValue = "") String version,
      @RequestParam(defaultValue = "") String predicate, @RequestParam(required = false) UUID objectId) {
    String page = "/crates/" + crateId + "/memory/records/" + recordId;
    var result = redirected(page, () -> {
      switch (action) {
        case "rename" -> memoryRecords.rename(crateId, recordId, name);
        case "retype" -> memoryRecords.retype(crateId, recordId, type);
        case "add-alias" -> memoryRecords.addAlias(crateId, recordId, alias);
        case "remove-alias" -> memoryRecords.removeAlias(crateId, recordId, alias);
        case "delete" -> memoryRecords.delete(crateId, recordId);
        case "add-fact" -> memoryRecords.addFact(crateId, recordId, field, value, statement);
        case "connect" -> memoryRecords.connect(crateId, recordId, predicate, objectId, statement);
        case "confirm" -> memoryRecords.confirm(crateId, factId, version);
        case "correct" -> memoryRecords.correct(crateId, factId, version, value, statement);
        case "end" -> memoryRecords.end(crateId, factId, version);
        case "delete-fact" -> memoryRecords.deleteFact(crateId, factId, version);
        default -> throw new IllegalArgumentException("Unknown action " + action);
      }
    });
    return "delete".equals(action) && !result.contains("error=") ? "redirect:/crates/" + crateId + "/memory?tab=records" : result;
  }

  /** Runs an edit and returns to the page, with the reason when it was refused. */
  private static String redirected(String page, Runnable work) {
    String separator = page.contains("?") ? "&" : "?";
    try {
      work.run();
      return "redirect:" + page + separator + "saved";
    } catch (IllegalArgumentException | IllegalStateException | java.util.NoSuchElementException e) {
      return "redirect:" + page + separator + "error=" + URLEncoder.encode(String.valueOf(e.getMessage()), StandardCharsets.UTF_8);
    }
  }

  @GetMapping("/memory/session")
  String memorySession(@PathVariable UUID crateId, @RequestParam(defaultValue = "") String id,
      @RequestParam(defaultValue = "0") int page, Model model) {
    access.require(crateId, CrateMember.Role.VIEWER);
    int size = 50;
    var entries = memoryService.list(crateId, size, Math.max(0, page) * size, true, id);
    var summary = memoryService.summary(crateId, id);
    model.addAttribute("sessionId", id);
    model.addAttribute("entries", entries.entries());
    model.addAttribute("total", entries.total());
    model.addAttribute("page", Math.max(0, page));
    model.addAttribute("hasNext", (long) (Math.max(0, page) + 1) * size < entries.total());
    model.addAttribute("summary", summary);
    model.addAttribute("sections", summarySections(summary == null ? null : summary.summary()));
    model.addAttribute("sessionsEnabled", memoryService.sessionsEnabled(crateId));
    var window = memoryService.windowOf(crateId, id);
    model.addAttribute("window", window == null ? null : window.window());
    model.addAttribute("windowIds", window == null ? java.util.Set.of()
        : window.entries().stream().map(m -> m.entry().id()).collect(java.util.stream.Collectors.toSet()));
    model.addAttribute("costs", window == null ? java.util.Map.of()
        : memoryService.tokenCosts(crateId, entries.entries().stream().map(e -> e.id()).toList()));
    return "memory-session";
  }

  @GetMapping("/operations")
  String operations(@PathVariable UUID crateId,Model model) {
    model.addAttribute("properties", properties);
    model.addAttribute("indexHealth", index.health(crateId));
    model.addAttribute("deadLetters", queue.deadLetters());
    model.addAttribute(
        "queueDepth",
        Arrays.stream(WorkStage.values())
            .collect(java.util.stream.Collectors.toMap(Enum::name, queue::depth)));
    return "operations";
  }

  private tech.wenisch.contextcrate.graph.GraphStore graphStore;
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setGraphStore(tech.wenisch.contextcrate.graph.GraphStore graphStore) { this.graphStore = graphStore; }

  @GetMapping("/settings")
  String settings(@PathVariable UUID crateId,Model model) {
    access.requireMutable(crateId,CrateMember.Role.OWNER);
    model.addAttribute("rag", ragSettings.current(crateId));
    model.addAttribute("memorySummary", memorySummarySettings.view(crateId));
    model.addAttribute("memory", memorySettings.current(crateId));
    model.addAttribute("graphStatus", graphStore == null ? tech.wenisch.contextcrate.graph.GraphModel.BuildStatus.NONE : graphStore.status(crateId));
    if (backendService != null) model.addAttribute("backends", backendService.view(crateId));
    if (systemPromptService != null) model.addAttribute("systemPrompt", systemPromptService.view(crateId));
    model.addAttribute("answering", properties.answering());
    var sharedSelection = providerSettings.selection(crateId);
    model.addAttribute("sharedSelection", sharedSelection);
    model.addAttribute("allowCustomEndpoints", providerSettings.allowCustomEndpoints(crateId));
    model.addAttribute("allowLocalModels", providerSettings.allowLocalModels(crateId));
    model.addAttribute("allowGraph", ragSettings.current(crateId).isGraphExtractionEnabled() || allowed(crateId).allows(tech.wenisch.contextcrate.role.Permission.GRAPH));
    model.addAttribute("allowVision", providerSettings.allowVisionDescriptions(crateId));
    model.addAttribute("sharedEmbeddings", sharedModels.options(crateId, SharedModel.Kind.EMBEDDING, sharedSelection.embedding()));
    model.addAttribute("sharedRerankings", sharedModels.options(crateId, SharedModel.Kind.RERANKING, sharedSelection.reranking()));
    model.addAttribute("sharedAnswers", sharedModels.options(crateId, SharedModel.Kind.ANSWER, sharedSelection.answering()));
    model.addAttribute("embeddingProvider", providerSettings.displayEmbedding(crateId));
    model.addAttribute("rerankingProvider", providerSettings.displayReranking(crateId));
    model.addAttribute("answerProvider", providerSettings.displayAnswer(crateId));
    model.addAttribute("embeddingInstalled", localEmbeddings.installed(providerSettings.effectiveEmbedding(crateId)));
    model.addAttribute("rerankingInstalled", localReranking.installed(providerSettings.effectiveReranking(crateId)));
    return "settings";
  }

  @GetMapping("/permissions")
  String permissions(@PathVariable UUID crateId, Model model) {
    model.addAttribute("members", crates.memberViews(crateId));
    model.addAttribute("roles", CrateMember.Role.values());
    model.addAttribute("addMemberRefusal", crates.addMemberRefusal(crateId));
    model.addAttribute("roleAccess", crates.roleAccess(crateId));
    return "permissions";
  }

  @PostMapping("/permissions/members")
  String addPermissionMember(@PathVariable UUID crateId, @RequestParam String email,
      @RequestParam CrateMember.Role role) {
    crates.addMember(crateId, email, role);
    return "redirect:/crates/" + crateId + "/permissions?memberSaved";
  }

  @PostMapping("/permissions/members/{userId}/role")
  String changePermissionRole(@PathVariable UUID crateId, @PathVariable UUID userId,
      @RequestParam CrateMember.Role role) {
    var member = crates.memberViews(crateId).stream()
        .filter(view -> view.member().getUserId().equals(userId)).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("Unknown crate member"));
    crates.addMember(crateId, member.email(), role);
    return "redirect:/crates/" + crateId + "/permissions?memberSaved";
  }

  @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
  ModelAndView rejected(HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response,
      RuntimeException error) throws java.io.IOException {
    String message = error.getMessage() == null ? "The change was rejected." : error.getMessage();
    String path = request.getRequestURI();
    if (path.endsWith("/permissions") || path.contains("/permissions/")) {
      String crateId = path.split("/")[2];
      return new ModelAndView("redirect:/crates/" + crateId + "/permissions?error="
          + URLEncoder.encode(message, StandardCharsets.UTF_8));
    }
    UiExceptionHandler.send(error, UiExceptionHandler.status(error), request, response);
    return null;
  }

  @PostMapping("/settings/general")
  String saveGeneralSettings(@PathVariable UUID crateId, @RequestParam String name,
      @RequestParam(defaultValue = "") String description) {
    crates.update(crateId, name, description);
    return "redirect:/crates/" + crateId + "/settings?generalSaved";
  }

  @PostMapping("/settings/memory")
  String saveMemorySettings(@PathVariable UUID crateId, @RequestParam(defaultValue = "smart") String memoryMode,
      @RequestParam(defaultValue = "6") int memoryLastK, @RequestParam(defaultValue = "4000") int memoryTokenBudget,
      @RequestParam(defaultValue = "o200k_base") String memoryTokenizer, @RequestParam(defaultValue = "false") boolean sessionsEnabled,
      @RequestParam(defaultValue = "false") boolean memoryWaitForStore,
      @RequestParam(defaultValue = "false") boolean summaryEnabled,
      @RequestParam(defaultValue = "10") int summaryTriggerMessages,
      @RequestParam(defaultValue = "") String summaryModelChoice, @RequestParam(defaultValue = "") String summaryBaseUrl,
      @RequestParam(defaultValue = "") String summaryModel, @RequestParam(defaultValue = "") String summaryApiKey,
      @RequestParam(defaultValue = "120") int summaryTimeoutSeconds,
      @RequestParam(defaultValue = "both") String memoryEntitySource,
      @RequestParam(defaultValue = "false") boolean memoryFactsEnabled,
      @RequestParam(defaultValue = "false") boolean memoryRelationsEnabled,
      @RequestParam(defaultValue = "2") int memoryHopDepth,
      @RequestParam(defaultValue = "20") int memoryMaxPaths,
      @RequestParam(required = false) String retrievalMode,
      @RequestParam(required = false) String retrievalStrategy,
      @RequestParam(required = false) String propositionFailurePolicy,
      @RequestParam(required = false) Double fusionVectorWeight,
      @RequestParam(required = false) Integer indexingMaxParallelRequests) {
    access.requireMutable(crateId, CrateMember.Role.OWNER);
    boolean rebuildNeeded = false;
    try {
      // The retrieval settings are shared with RAG crates; fields that are not sent keep their value.
      var rag = ragSettings.current(crateId);
      String strategy = retrievalStrategy == null ? rag.getRetrievalStrategy() : retrievalStrategy;
      String policy = propositionFailurePolicy == null ? rag.getPropositionFailurePolicy() : propositionFailurePolicy;
      if (retrievalMode != null || retrievalStrategy != null || propositionFailurePolicy != null
          || fusionVectorWeight != null || indexingMaxParallelRequests != null) {
        rebuildNeeded = !strategy.equals(rag.getRetrievalStrategy()) || !policy.equals(rag.getPropositionFailurePolicy());
        ragSettings.updateRetrieval(crateId, retrievalMode == null ? rag.getRetrievalMode() : retrievalMode, strategy, policy,
            fusionVectorWeight == null ? rag.getFusionVectorWeight() : fusionVectorWeight,
            indexingMaxParallelRequests == null ? rag.getIndexingMaxParallelRequests() : indexingMaxParallelRequests);
      }
      memorySettings.updateMode(crateId, memoryMode, memoryLastK);
      memorySettings.updateTokens(crateId, memoryTokenBudget, memoryTokenizer);
      memorySettings.updateSessions(crateId, sessionsEnabled);
      memorySettings.updateWaitForStore(crateId, memoryWaitForStore);
      memorySettings.updateEntitySource(crateId, memoryEntitySource);
      memorySettings.updateFacts(crateId, memoryFactsEnabled);
      boolean connected = memorySettings.current(crateId).isRelationsEnabled();
      memorySettings.updateConnections(crateId, memoryRelationsEnabled, memoryHopDepth, memoryMaxPaths);
      if (!connected && memoryRelationsEnabled && memoryFacts != null) memoryFacts.linkValues(crateId);
      memorySummarySettings.update(crateId, summaryEnabled, summaryTriggerMessages);
      UUID shared = summaryModelChoice.isBlank() || summaryModelChoice.equals("own") ? null : UUID.fromString(summaryModelChoice);
      memorySummarySettings.updateModel(crateId, shared, summaryBaseUrl, summaryModel, summaryApiKey, summaryTimeoutSeconds);
    } catch (IllegalArgumentException e) {
      return "redirect:/crates/" + crateId + "/settings?memoryError=" + java.net.URLEncoder.encode(e.getMessage(), java.nio.charset.StandardCharsets.UTF_8) + "#memory";
    }
    if (rebuildNeeded) rebuild.rebuildAsync(crateId);
    return "redirect:/crates/" + crateId + "/settings?memorySaved" + (rebuildNeeded ? "&rebuildScheduled" : "") + "#memory";
  }

  @PostMapping("/settings/system-prompt")
  String saveSystemPrompt(@PathVariable UUID crateId, @RequestParam(defaultValue = "") String systemPrompt) {
    try {
      systemPromptService.update(crateId, systemPrompt);
    } catch (IllegalArgumentException | IllegalStateException e) {
      return "redirect:/crates/" + crateId + "/settings?systemPromptError=" + java.net.URLEncoder.encode(e.getMessage(), java.nio.charset.StandardCharsets.UTF_8) + "#system-prompt";
    }
    return "redirect:/crates/" + crateId + "/settings?systemPromptSaved#system-prompt";
  }

  @PostMapping("/settings/rag")
  String saveRagSettings(
      @PathVariable UUID crateId,@RequestParam(defaultValue = "false") boolean strictGrounding,
      @RequestParam(defaultValue = "false") boolean allowClientHistory,
      @RequestParam(defaultValue = "false") boolean inlineCitations,
      @RequestParam(defaultValue = "false") boolean structuredSources,
      @RequestParam(defaultValue = "false") boolean gradingEnabled,
      @RequestParam(defaultValue = "false") boolean answerVerificationEnabled,
      @RequestParam(defaultValue = "revise-once") String answerVerificationFailureAction,
      @RequestParam String retrievalMode,
      @RequestParam(defaultValue="standard") String retrievalStrategy,
      @RequestParam(defaultValue="fail-indexing") String propositionFailurePolicy,
      @RequestParam int sourceLimit,
      @RequestParam(defaultValue = "false") boolean queryTransformationEnabled,
      @RequestParam(required = false) java.util.List<String> queryTransformationStrategies,
      @RequestParam(defaultValue = "false") boolean hydeEnabled,
      @RequestParam(defaultValue = "false") boolean adaptiveRetrievalEnabled,
      @RequestParam(defaultValue = "false") boolean graphExtractionEnabled,
      @RequestParam(defaultValue = "false") boolean graphRetrievalEnabled,
      @RequestParam(required = false) String graphSearchMode,
      @RequestParam(required = false) Integer graphExtractionMaxTokens,
      @RequestParam(required = false) Integer indexingMaxParallelRequests,
      @RequestParam(defaultValue = "false") boolean hierarchicalEnabled,
      @RequestParam(defaultValue = "4") int hierarchicalTopK,
      @RequestParam(defaultValue = "false") boolean captionsEnabled,
      @RequestParam(defaultValue = "false") boolean dartboardEnabled,
      @RequestParam(defaultValue = "3") int dartboardOversampling,
      @RequestParam(defaultValue = "1.0") double dartboardRelevanceWeight,
      @RequestParam(defaultValue = "1.0") double dartboardDiversityWeight,
      @RequestParam(defaultValue = "0.1") double dartboardSigma,
      @RequestParam(defaultValue = "false") boolean feedbackEnabled,
      @RequestParam(defaultValue = "168") int feedbackLinkTtlHours,
      @RequestParam(defaultValue = "false") boolean feedbackRetrievalEnabled,
      @RequestParam(defaultValue = "10") int feedbackRetrievalMaxPerDocument,
      @RequestParam(defaultValue = "false") boolean feedbackEnrichmentEnabled,
      @RequestParam(defaultValue = "24") int feedbackEnrichmentIntervalHours,
      @RequestParam(defaultValue = "4") int feedbackEnrichmentMinQuality,
      @RequestParam(defaultValue = "3") int feedbackEnrichmentMinRelevance,
      @RequestParam(defaultValue = "false") boolean feedbackEnrichmentRequiresApproval,
      @RequestParam(defaultValue = "0.5") double fusionVectorWeight,
      @RequestParam(defaultValue = "0") int contextWindow,
      @RequestParam(defaultValue = "false") boolean contextCompression,
      @RequestParam(defaultValue = "false") boolean sendImages,
      @RequestParam(defaultValue = "false") boolean includeImages,
      @RequestParam(defaultValue = "false") boolean allowClientTools,
      @RequestParam(defaultValue = "false") boolean enrichmentEnabled,
      @RequestParam(defaultValue = "5") int enrichmentQuestions,
      @RequestParam(defaultValue = "off") String contextHeaderVariant,
      @RequestParam(defaultValue = "1000") int contextHeaderWords,
      @RequestParam(defaultValue = "false") boolean imageIndexingEnabled,
      @RequestParam(defaultValue = "false") boolean imageDescriptionEnabled,
      @RequestParam(defaultValue = "") String imageVisionModelId,
      @RequestParam(defaultValue = "200") int imageMaxPerRun,
      @RequestParam(defaultValue = "5242880") int imageMaxBytes,
      @RequestParam(defaultValue = "64") int imageMinSize,
      @RequestParam(defaultValue = "") String imageSkipPatterns) {
    access.requireMutable(crateId,CrateMember.Role.OWNER);
    var previous=ragSettings.current(crateId);boolean changed=!contextHeaderVariant.equals(previous.getContextHeaderVariant())||(tech.wenisch.contextcrate.service.ContextHeaderService.enabled(contextHeaderVariant)&&contextHeaderWords!=previous.getContextHeaderWords())||!retrievalStrategy.equals(previous.getRetrievalStrategy())||!propositionFailurePolicy.equals(previous.getPropositionFailurePolicy())||enrichmentEnabled!=previous.isEnrichmentEnabled()||(enrichmentEnabled&&enrichmentQuestions!=previous.getEnrichmentQuestions())||(hierarchicalEnabled&&!previous.isHierarchicalEnabled())||captionsEnabled!=previous.isCaptionsEnabled()||(graphExtractionEnabled&&!previous.isGraphExtractionEnabled());ragSettings.update(crateId,strictGrounding,allowClientHistory,inlineCitations,structuredSources,gradingEnabled,answerVerificationEnabled,answerVerificationFailureAction,retrievalMode,retrievalStrategy,propositionFailurePolicy,sourceLimit);ragSettings.updateQueryTransformation(crateId,queryTransformationEnabled,queryTransformationStrategies);ragSettings.updateFusion(crateId,fusionVectorWeight);ragSettings.updateSendImages(crateId,sendImages);ragSettings.updateIncludeImages(crateId,includeImages);ragSettings.updateAllowClientTools(crateId,allowClientTools);ragSettings.updateHyde(crateId,hydeEnabled);ragSettings.updateAdaptiveRetrieval(crateId,adaptiveRetrievalEnabled);ragSettings.updateGraphRag(crateId,graphExtractionEnabled,graphRetrievalEnabled,graphSearchMode);if(graphExtractionMaxTokens!=null)ragSettings.updateGraphExtractionMaxTokens(crateId,graphExtractionMaxTokens);
    if (indexingMaxParallelRequests != null) ragSettings.updateIndexingMaxParallelRequests(crateId, indexingMaxParallelRequests);
    ragSettings.updateHierarchical(crateId,hierarchicalEnabled,hierarchicalTopK);ragSettings.updateCaptions(crateId,captionsEnabled);ragSettings.updateDartboard(crateId,dartboardEnabled,dartboardOversampling,dartboardRelevanceWeight,dartboardDiversityWeight,dartboardSigma);ragSettings.updateContextWindow(crateId,contextWindow);ragSettings.updateContextCompression(crateId,contextCompression);ragSettings.updateEnrichment(crateId,enrichmentEnabled,enrichmentQuestions);ragSettings.updateContextHeader(crateId,contextHeaderVariant,contextHeaderWords);ragSettings.updateImages(crateId,imageIndexingEnabled,imageDescriptionEnabled,imageVisionModelId.isBlank()?null:UUID.fromString(imageVisionModelId),imageMaxPerRun,imageMaxBytes,imageMinSize,imageSkipPatterns);if(changed)rebuild.rebuildAsync(crateId);
    ragSettings.updateFeedback(crateId,feedbackEnabled,feedbackLinkTtlHours,feedbackRetrievalEnabled,feedbackRetrievalMaxPerDocument,feedbackEnrichmentEnabled,feedbackEnrichmentIntervalHours,feedbackEnrichmentMinQuality,feedbackEnrichmentMinRelevance,feedbackEnrichmentRequiresApproval);
    return "redirect:/crates/"+crateId+"/settings?saved"+(changed?"&rebuildScheduled":"");
  }

  private static String sharedId(String providerChoice) {
    return providerChoice != null && providerChoice.startsWith("shared:") ? providerChoice.substring("shared:".length()) : null;
  }

  @PostMapping("/settings/providers")
  String saveProviderSettings(
      @PathVariable UUID crateId,@RequestParam(defaultValue="false") boolean embeddingsEnabled, @RequestParam String embeddingProvider,
      @RequestParam String embeddingModelId, @RequestParam String embeddingRevision, @RequestParam String embeddingDownloadUrl,
      @RequestParam String embeddingCachePath, @RequestParam(required=false) String embeddingModelPath,
      @RequestParam(required=false) String embeddingBaseUrl, @RequestParam(required=false) String embeddingRemoteModel,
      @RequestParam(required=false) String embeddingApiKey, @RequestParam int embeddingDimensions,
      @RequestParam int embeddingMaxInputCharacters,
      @RequestParam(defaultValue="false") boolean embeddingAutomaticLimitRecovery,
      @RequestParam(defaultValue="false") boolean rerankingEnabled, @RequestParam String rerankingProvider,
      @RequestParam int rerankingCandidateLimit, @RequestParam(required=false) String rerankingModelId,
      @RequestParam(required=false) String rerankingRevision, @RequestParam(required=false) String rerankingDownloadUrl,
      @RequestParam(required=false) String rerankingCachePath, @RequestParam(required=false) String rerankingModelPath,
      @RequestParam(required=false) String rerankingBaseUrl, @RequestParam(required=false) String rerankingRemoteModel,
      @RequestParam(required=false) String rerankingApiKey, @RequestParam int rerankingMaxInputCharacters,
      @RequestParam int rerankingTimeoutSeconds,
      @RequestParam(defaultValue="false") boolean llmRerankEnabled, @RequestParam(defaultValue="4") int llmRerankTopN,
      @RequestParam(defaultValue="false") boolean answeringEnabled, @RequestParam(required=false) String answeringBaseUrl,
      @RequestParam(required=false) String answeringModel, @RequestParam(required=false) String answeringApiKey,
      @RequestParam(required=false) String answeringSharedModelId) {
    access.requireMutable(crateId,CrateMember.Role.OWNER);
    // The provider drop-downs offer administrator-managed models as "shared:<id>".
    String embeddingSharedModelId=sharedId(embeddingProvider),rerankingSharedModelId=sharedId(rerankingProvider);
    if(embeddingSharedModelId!=null)embeddingProvider="openai-compatible";
    if(rerankingSharedModelId!=null)rerankingProvider="cohere-compatible";
    ragSettings.updateLlmRerank(crateId,llmRerankEnabled,llmRerankTopN);
    var previous = providerSettings.effectiveEmbedding(crateId);var previousAnswer=providerSettings.effectiveAnswer(crateId);
    providerSettings.update(crateId,new RuntimeProviderSettings.ProviderForm(embeddingsEnabled,embeddingProvider,embeddingModelId,embeddingRevision,embeddingDownloadUrl,embeddingCachePath,embeddingModelPath,embeddingBaseUrl,embeddingRemoteModel,embeddingApiKey,embeddingDimensions,embeddingMaxInputCharacters,embeddingAutomaticLimitRecovery,rerankingEnabled,rerankingProvider,rerankingCandidateLimit,rerankingModelId,rerankingRevision,rerankingDownloadUrl,rerankingCachePath,rerankingModelPath,rerankingBaseUrl,rerankingRemoteModel,rerankingApiKey,rerankingMaxInputCharacters,rerankingTimeoutSeconds,answeringEnabled,answeringBaseUrl,answeringModel,answeringApiKey,embeddingSharedModelId,rerankingSharedModelId,answeringSharedModelId));
    if (!previous.toString().equals(providerSettings.effectiveEmbedding(crateId).toString())||(("proposition".equals(ragSettings.current(crateId).getRetrievalStrategy())||ragSettings.current(crateId).isEnrichmentEnabled()||ragSettings.current(crateId).isHierarchicalEnabled()||ragSettings.current(crateId).isCaptionsEnabled()||tech.wenisch.contextcrate.service.ContextHeaderService.enabled(ragSettings.current(crateId).getContextHeaderVariant()))&&!previousAnswer.toString().equals(providerSettings.effectiveAnswer(crateId).toString())))
      rebuild.rebuildAsync(crateId);
    return "redirect:/crates/"+crateId+"/settings?providersSaved";
  }

  /** The only route that fetches a model: an owner confirmed it. The download runs in the background. */
  @PostMapping("/settings/providers/local/download")
  @ResponseBody
  ModelDownload downloadLocalModel(@PathVariable UUID crateId) {
    access.requireMutable(crateId,CrateMember.Role.OWNER);
    if (!"local".equals(providerSettings.effectiveEmbedding(crateId).provider()))
      throw new IllegalStateException("Select and save the local embedding provider before downloading a model");
    // Once the model is there, the crate's documents get their vectors.
    modelDownloads.start(crateId,Kind.EMBEDDING,localEmbeddings::downloadModel,()->rebuild.rebuildAsync(crateId));
    return embeddingDownload(crateId);
  }

  @GetMapping("/settings/providers/local/download")
  @ResponseBody
  ModelDownload localModelStatus(@PathVariable UUID crateId) {
    access.requireMutable(crateId,CrateMember.Role.OWNER);
    return embeddingDownload(crateId);
  }

  @PostMapping("/settings/providers/reranking/local/download")
  @ResponseBody
  ModelDownload downloadLocalRerankingModel(@PathVariable UUID crateId) {
    access.requireMutable(crateId,CrateMember.Role.OWNER);
    modelDownloads.start(crateId,Kind.RERANKING,reranking::downloadModel,()->{});
    return rerankingDownload(crateId);
  }

  @GetMapping("/settings/providers/reranking/local/download")
  @ResponseBody
  ModelDownload localRerankingModelStatus(@PathVariable UUID crateId) {
    access.requireMutable(crateId,CrateMember.Role.OWNER);
    return rerankingDownload(crateId);
  }

  record ModelDownload(String state, String message, boolean installed) {}

  private ModelDownload embeddingDownload(UUID crateId) {
    var status=modelDownloads.status(crateId,Kind.EMBEDDING);
    return new ModelDownload(status.state().name(),status.message(),localEmbeddings.installed(providerSettings.effectiveEmbedding(crateId)));
  }

  private ModelDownload rerankingDownload(UUID crateId) {
    var status=modelDownloads.status(crateId,Kind.RERANKING);
    return new ModelDownload(status.state().name(),status.message(),localReranking.installed(providerSettings.effectiveReranking(crateId)));
  }

  @GetMapping("/api-keys")
  String crateApiKeys(@PathVariable UUID crateId, Model model) {
    access.requireMutable(crateId, CrateMember.Role.OWNER);
    model.addAttribute("keys", apiKeys.crateKeys(crateId));
    model.addAttribute("keysAllowed", allowed(crateId).allows(tech.wenisch.contextcrate.role.Permission.CRATE_API_KEYS));
    return "crate-api-keys";
  }

  @PostMapping("/api-keys")
  String createApiKey(@PathVariable UUID crateId, @RequestParam String name,
      @RequestParam CrateMember.Role role, RedirectAttributes redirect) {
    access.requireMutable(crateId, CrateMember.Role.OWNER);
    try {
      redirect.addFlashAttribute("createdToken", apiKeys.createCrate(crateId, name, role));
    } catch (IllegalArgumentException | tech.wenisch.contextcrate.role.LimitExceededException e) {
      redirect.addFlashAttribute("keyError", e.getMessage());
    }
    return "redirect:/crates/" + crateId + "/api-keys";
  }

  @PostMapping("/api-keys/{id}/revoke")
  String revokeApiKey(@PathVariable UUID crateId, @PathVariable UUID id) {
    access.requireMutable(crateId, CrateMember.Role.OWNER);
    apiKeys.revokeCrate(crateId, id);
    return "redirect:/crates/" + crateId + "/api-keys";
  }
}
