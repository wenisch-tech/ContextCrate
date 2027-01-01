package tech.wenisch.contextcrate.web;

import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.service.*;

@RestController
@RequestMapping("/api/v1/crates/{crateId}/settings")
public class CrateSettingsApiController {
  private final CrateAccessService access;private final RagSettingsService rag;
  private final RuntimeProviderSettings providers;private final IndexRebuildService rebuild;private final SharedModelService sharedModels;
  public CrateSettingsApiController(CrateAccessService access,RagSettingsService rag,
      RuntimeProviderSettings providers,IndexRebuildService rebuild,SharedModelService sharedModels){this.sharedModels=sharedModels;
    this.access=access;this.rag=rag;this.providers=providers;this.rebuild=rebuild;
  }
  private SystemPromptService systemPrompts;
  @org.springframework.beans.factory.annotation.Autowired(required=false) void setSystemPrompts(SystemPromptService systemPrompts){this.systemPrompts=systemPrompts;}
  /** The crate's system prompt and whether the administrator allows it (owners). */
  @GetMapping("/system-prompt") public SystemPromptService.View systemPrompt(@PathVariable UUID crateId){return systemPrompts.view(crateId);}
  /** Sets the crate's system prompt; refused while the administrator has not enabled crate system prompts. */
  @PutMapping("/system-prompt") public SystemPromptService.View systemPrompt(@PathVariable UUID crateId,@RequestBody SystemPromptRequest r){return systemPrompts.update(crateId,r.systemPrompt());}
  public record SystemPromptRequest(String systemPrompt){}
  @GetMapping("/rag") public RagSettings rag(@PathVariable UUID crateId){
    access.require(crateId,CrateMember.Role.VIEWER);return rag.current(crateId);
  }
  @PutMapping("/rag") public RagSettings rag(@PathVariable UUID crateId,@RequestBody RagRequest r){
    access.requireMutable(crateId,CrateMember.Role.OWNER);
    var current=rag.current(crateId);
    String oldStrategy=current.getRetrievalStrategy(),oldPolicy=current.getPropositionFailurePolicy();
    String strategy=r.retrievalStrategy()==null?oldStrategy:r.retrievalStrategy(),policy=r.propositionFailurePolicy()==null?oldPolicy:r.propositionFailurePolicy();
    RagSettings updated=rag.update(crateId,r.strictGrounding(),r.allowClientHistory(),r.inlineCitations(),r.structuredSources(),r.gradingEnabled()==null?current.isGradingEnabled():r.gradingEnabled(),r.answerVerificationEnabled()==null?current.isAnswerVerificationEnabled():r.answerVerificationEnabled(),r.answerVerificationFailureAction()==null?current.getAnswerVerificationFailureAction():r.answerVerificationFailureAction(),r.retrievalMode(),strategy,policy,r.sourceLimit());
    if(r.queryTransformationEnabled()!=null||r.queryTransformationStrategies()!=null){
      boolean enabled=r.queryTransformationEnabled()==null?current.isQueryTransformationEnabled():r.queryTransformationEnabled();
      updated=rag.updateQueryTransformation(crateId,enabled,r.queryTransformationStrategies()==null?java.util.List.of(current.getQueryTransformationStrategies()):r.queryTransformationStrategies());
    }
    if(r.fusionVectorWeight()!=null)updated=rag.updateFusion(crateId,r.fusionVectorWeight());
    if(r.hydeEnabled()!=null)updated=rag.updateHyde(crateId,r.hydeEnabled());
    if(r.adaptiveRetrievalEnabled()!=null)updated=rag.updateAdaptiveRetrieval(crateId,r.adaptiveRetrievalEnabled());
    boolean graphChanged=r.graphExtractionEnabled()!=null&&r.graphExtractionEnabled()&&!current.isGraphExtractionEnabled();
    if(r.graphExtractionEnabled()!=null||r.graphRetrievalEnabled()!=null||r.graphSearchMode()!=null)
      updated=rag.updateGraphRag(crateId,r.graphExtractionEnabled()==null?current.isGraphExtractionEnabled():r.graphExtractionEnabled(),
          r.graphRetrievalEnabled()==null?current.isGraphRetrievalEnabled():r.graphRetrievalEnabled(),r.graphSearchMode());
    if(r.dartboardEnabled()!=null||r.dartboardOversampling()!=null||r.dartboardRelevanceWeight()!=null||r.dartboardDiversityWeight()!=null||r.dartboardSigma()!=null){
      updated=rag.updateDartboard(crateId,r.dartboardEnabled()==null?current.isDartboardEnabled():r.dartboardEnabled(),
          r.dartboardOversampling()==null?current.getDartboardOversampling():r.dartboardOversampling(),
          r.dartboardRelevanceWeight()==null?current.getDartboardRelevanceWeight():r.dartboardRelevanceWeight(),
          r.dartboardDiversityWeight()==null?current.getDartboardDiversityWeight():r.dartboardDiversityWeight(),
          r.dartboardSigma()==null?current.getDartboardSigma():r.dartboardSigma());
    }
    boolean captionsChanged=false;
    if(r.captionsEnabled()!=null){updated=rag.updateCaptions(crateId,r.captionsEnabled());captionsChanged=r.captionsEnabled()!=current.isCaptionsEnabled();}
    boolean hierarchicalChanged=false;
    if(r.hierarchicalEnabled()!=null||r.hierarchicalTopK()!=null){
      boolean on=r.hierarchicalEnabled()==null?current.isHierarchicalEnabled():r.hierarchicalEnabled();
      updated=rag.updateHierarchical(crateId,on,r.hierarchicalTopK()==null?current.getHierarchicalTopK():r.hierarchicalTopK());
      hierarchicalChanged=on&&!current.isHierarchicalEnabled();
    }
    boolean enrichmentChanged=false;
    if(r.enrichmentEnabled()!=null||r.enrichmentQuestions()!=null){
      boolean on=r.enrichmentEnabled()==null?current.isEnrichmentEnabled():r.enrichmentEnabled();
      int questions=r.enrichmentQuestions()==null?current.getEnrichmentQuestions():r.enrichmentQuestions();
      boolean wasOn=current.isEnrichmentEnabled();int wasQuestions=current.getEnrichmentQuestions();
      updated=rag.updateEnrichment(crateId,on,questions);
      enrichmentChanged=on!=wasOn||(on&&questions!=wasQuestions);
    }
    if(r.contextWindow()!=null)updated=rag.updateContextWindow(crateId,r.contextWindow());
    if(r.contextCompression()!=null)updated=rag.updateContextCompression(crateId,r.contextCompression());
    boolean headerChanged=false;
    if(r.contextHeaderVariant()!=null||r.contextHeaderWords()!=null){
      String variant=r.contextHeaderVariant()==null?current.getContextHeaderVariant():r.contextHeaderVariant().strip().toLowerCase(java.util.Locale.ROOT);
      int words=r.contextHeaderWords()==null?current.getContextHeaderWords():r.contextHeaderWords();
      String oldVariant=current.getContextHeaderVariant();int oldWords=current.getContextHeaderWords();
      updated=rag.updateContextHeader(crateId,variant,words);
      headerChanged=!variant.equals(oldVariant)||(tech.wenisch.contextcrate.service.ContextHeaderService.enabled(variant)&&words!=oldWords);
    }
    if(r.imageIndexingEnabled()!=null||r.imageDescriptionEnabled()!=null||r.imageVisionModelId()!=null||r.imageMaxPerRun()!=null||r.imageMaxBytes()!=null||r.imageMinSize()!=null||r.imageSkipPatterns()!=null){
      updated=rag.updateImages(crateId,r.imageIndexingEnabled()==null?current.isImageIndexingEnabled():r.imageIndexingEnabled(),r.imageDescriptionEnabled()==null?current.isImageDescriptionEnabled():r.imageDescriptionEnabled(),r.imageVisionModelId()==null?current.getImageVisionModelId():r.imageVisionModelId(),r.imageMaxPerRun()==null?current.getImageMaxPerRun():r.imageMaxPerRun(),r.imageMaxBytes()==null?current.getImageMaxBytes():r.imageMaxBytes(),r.imageMinSize()==null?current.getImageMinSize():r.imageMinSize(),r.imageSkipPatterns()==null?current.getImageSkipPatterns():r.imageSkipPatterns());
    }
    if(r.sendImagesToModel()!=null)updated=rag.updateSendImages(crateId,r.sendImagesToModel());
    if(r.includeImagesInAnswer()!=null)updated=rag.updateIncludeImages(crateId,r.includeImagesInAnswer());
    if(r.allowClientTools()!=null)updated=rag.updateAllowClientTools(crateId,r.allowClientTools());
    if(r.indexingMaxParallelRequests()!=null)updated=rag.updateIndexingMaxParallelRequests(crateId,r.indexingMaxParallelRequests());
    if(!strategy.equals(oldStrategy)||!policy.equals(oldPolicy)||headerChanged||enrichmentChanged||hierarchicalChanged||captionsChanged||graphChanged)rebuild.rebuildAsync(crateId);return updated;
  }
  @GetMapping("/providers") public ProviderView providers(@PathVariable UUID crateId){
    access.requireMutable(crateId,CrateMember.Role.OWNER);
    var e=providers.displayEmbedding(crateId);var r=providers.displayReranking(crateId);var a=providers.displayAnswer(crateId);var sel=providers.selection(crateId);
    return new ProviderView(e.enabled(),e.provider(),e.localModelId(),e.localRevision(),
        e.localDownloadUrl(),e.localCachePath().toString(),e.localModelPath()==null?null:e.localModelPath().toString(),
        e.openaiBaseUrl(),e.openaiModel(),e.openaiDimensions(),e.openaiMaxInputCharacters(),e.automaticLimitRecovery(),e.effectiveOpenaiMaxInputCharacters(),r.enabled(),r.provider(),r.candidateLimit(),r.localModelId(),r.localRevision(),r.localDownloadUrl(),r.localCachePath().toString(),r.localModelPath()==null?null:r.localModelPath().toString(),r.cohereBaseUrl(),r.cohereModel(),r.cohereMaxInputCharacters(),r.cohereTimeoutSeconds(),a.enabled(),a.baseUrl(),a.model(),sel.embedding(),sel.reranking(),sel.answering());
  }
  @GetMapping("/shared-models") public SharedModelOptions sharedModels(@PathVariable UUID crateId){
    access.requireMutable(crateId,CrateMember.Role.OWNER);var sel=providers.selection(crateId);
    return new SharedModelOptions(sharedModels.options(crateId,SharedModel.Kind.EMBEDDING,sel.embedding()),sharedModels.options(crateId,SharedModel.Kind.RERANKING,sel.reranking()),sharedModels.options(crateId,SharedModel.Kind.ANSWER,sel.answering()));
  }
  @PutMapping("/providers") public ProviderView providers(@PathVariable UUID crateId,@RequestBody RuntimeProviderSettings.ProviderForm form){
    access.require(crateId,CrateMember.Role.OWNER);
    var previous=providers.effectiveEmbedding(crateId);var previousAnswer=providers.effectiveAnswer(crateId);providers.update(crateId,form);
    var current=providers.effectiveEmbedding(crateId);
    if(!previous.toString().equals(current.toString())||(("proposition".equals(rag.current(crateId).getRetrievalStrategy())||rag.current(crateId).isEnrichmentEnabled()||rag.current(crateId).isHierarchicalEnabled()||rag.current(crateId).isCaptionsEnabled()||tech.wenisch.contextcrate.service.ContextHeaderService.enabled(rag.current(crateId).getContextHeaderVariant()))&&!previousAnswer.toString().equals(providers.effectiveAnswer(crateId).toString())))rebuild.rebuildAsync(crateId);
    return providers(crateId);
  }
  public record FeedbackSettingsRequest(boolean enabled,Integer linkTtlHours,boolean retrievalEnabled,Integer maxPerDocument,boolean enrichmentEnabled,Integer intervalHours,Integer minQuality,Integer minRelevance,Boolean requiresApproval){}
  /**
   * Memory crates: the memory's own settings and the retrieval settings it shares with RAG crates. Fields that are not
   * sent keep their value. All but a changed retrieval strategy take effect immediately.
   */
  @PutMapping("/memory")
  public MemorySettingsView updateMemory(@PathVariable UUID crateId,@RequestBody MemorySettingsRequest r){
    access.requireMutable(crateId,CrateMember.Role.OWNER);
    boolean rebuildNeeded=false;
    if(r.retrievalMode()!=null||r.retrievalStrategy()!=null||r.propositionFailurePolicy()!=null||r.fusionVectorWeight()!=null||r.indexingMaxParallelRequests()!=null){
      var current=rag.current(crateId);
      String strategy=r.retrievalStrategy()==null?current.getRetrievalStrategy():r.retrievalStrategy();
      String policy=r.propositionFailurePolicy()==null?current.getPropositionFailurePolicy():r.propositionFailurePolicy();
      rebuildNeeded=!strategy.equals(current.getRetrievalStrategy())||!policy.equals(current.getPropositionFailurePolicy());
      rag.updateRetrieval(crateId,r.retrievalMode()==null?current.getRetrievalMode():r.retrievalMode(),strategy,policy,
          r.fusionVectorWeight()==null?current.getFusionVectorWeight():r.fusionVectorWeight(),
          r.indexingMaxParallelRequests()==null?current.getIndexingMaxParallelRequests():r.indexingMaxParallelRequests());
    }
    var c=memory.current(crateId);
    memory.updateMode(crateId,r.memoryMode()==null?c.getMode():r.memoryMode(),r.memoryLastK()==null?c.getLastK():r.memoryLastK());
    if(r.tokenBudget()!=null||r.tokenizer()!=null)memory.updateTokens(crateId,r.tokenBudget()==null?c.getTokenBudget():r.tokenBudget(),r.tokenizer()==null?c.getTokenizer():r.tokenizer());
    if(r.sessionsEnabled()!=null)memory.updateSessions(crateId,r.sessionsEnabled());
    if(r.waitForStore()!=null)memory.updateWaitForStore(crateId,r.waitForStore());
    if(r.entitySource()!=null)memory.updateEntitySource(crateId,r.entitySource());
    if(r.factsEnabled()!=null)memory.updateFacts(crateId,r.factsEnabled());
    if(r.relationsEnabled()!=null||r.hopDepth()!=null||r.maxPaths()!=null)
      memory.updateConnections(crateId,r.relationsEnabled()==null?c.isRelationsEnabled():r.relationsEnabled(),
          r.hopDepth()==null?c.getHopDepth():r.hopDepth(),r.maxPaths()==null?c.getMaxPaths():r.maxPaths());
    if(Boolean.TRUE.equals(r.relationsEnabled())&&!c.isRelationsEnabled()&&memoryFacts!=null)memoryFacts.linkValues(crateId);
    if(rebuildNeeded)rebuild.rebuildAsync(crateId);
    var s=r.summary();
    if(s!=null){
      var cur=memorySummary.current(crateId);
      memorySummary.update(crateId,s.enabled()==null?cur.isEnabled():s.enabled(),s.triggerMessages()==null?cur.getTriggerMessages():s.triggerMessages());
      if(s.sharedModelId()!=null||s.baseUrl()!=null||s.model()!=null||s.apiKey()!=null||s.timeoutSeconds()!=null){
        boolean own=s.sharedModelId()==null&&(s.baseUrl()!=null||s.model()!=null||cur.getSharedModelId()==null);
        UUID shared=s.sharedModelId()!=null?s.sharedModelId():own?null:cur.getSharedModelId();
        memorySummary.updateModel(crateId,shared,s.baseUrl()!=null?s.baseUrl():cur.getBaseUrl(),s.model()!=null?s.model():cur.getModel(),s.apiKey(),s.timeoutSeconds()==null?cur.getTimeoutSeconds():s.timeoutSeconds());
      }
    }
    return memoryView(crateId);
  }
  @GetMapping("/memory")
  public MemorySettingsView memory(@PathVariable UUID crateId){access.require(crateId,CrateMember.Role.VIEWER);return memoryView(crateId);}
  private MemorySettingsView memoryView(UUID crateId){
    var c=memory.current(crateId);var shared=rag.current(crateId);
    return new MemorySettingsView(c.getMode(),c.getLastK(),c.getTokenBudget(),c.getTokenizer(),MemorySettings.TOKENIZERS,c.isSessionsEnabled(),
        memorySummary.view(crateId),c.getEntitySource(),c.isFactsEnabled(),c.isRelationsEnabled(),c.getHopDepth(),c.getMaxPaths(),
        shared.getRetrievalMode(),shared.getRetrievalStrategy(),shared.getPropositionFailurePolicy(),shared.getFusionVectorWeight(),shared.getIndexingMaxParallelRequests(),c.isWaitForStore());
  }
  private tech.wenisch.contextcrate.memory.MemorySettingsService memory;
  @org.springframework.beans.factory.annotation.Autowired void setMemorySettings(tech.wenisch.contextcrate.memory.MemorySettingsService value){this.memory=value;}
  private tech.wenisch.contextcrate.memory.MemoryFactService memoryFacts;
  @org.springframework.beans.factory.annotation.Autowired(required=false) void setMemoryFacts(tech.wenisch.contextcrate.memory.MemoryFactService value){this.memoryFacts=value;}
  private tech.wenisch.contextcrate.memory.MemorySummarySettingsService memorySummary;
  @org.springframework.beans.factory.annotation.Autowired void setMemorySummary(tech.wenisch.contextcrate.memory.MemorySummarySettingsService value){this.memorySummary=value;}
  /** The summary memory settings of a request; null fields keep the stored value. The API key is write-only. */
  public record MemorySummaryRequest(Boolean enabled,Integer triggerMessages,UUID sharedModelId,String baseUrl,String model,String apiKey,Integer timeoutSeconds){}
  public record MemorySettingsRequest(String memoryMode,Integer memoryLastK,Integer tokenBudget,String tokenizer,Boolean sessionsEnabled,MemorySummaryRequest summary,String entitySource,Boolean factsEnabled,
      Boolean relationsEnabled,Integer hopDepth,Integer maxPaths,String retrievalMode,String retrievalStrategy,String propositionFailurePolicy,Double fusionVectorWeight,Integer indexingMaxParallelRequests,Boolean waitForStore){}
  public record MemorySettingsView(String memoryMode,int memoryLastK,int tokenBudget,String tokenizer,java.util.List<String> tokenizers,boolean sessionsEnabled,tech.wenisch.contextcrate.memory.MemorySummarySettingsService.View summary,String entitySource,boolean factsEnabled,
      boolean relationsEnabled,int hopDepth,int maxPaths,String retrievalMode,String retrievalStrategy,String propositionFailurePolicy,double fusionVectorWeight,int indexingMaxParallelRequests,boolean waitForStore){}
  /** Answer feedback: ratings, feedback-weighted retrieval and periodic enrichment. Takes effect immediately. */
  @PutMapping("/rag/feedback")
  public RagSettings updateFeedback(@PathVariable UUID crateId,@RequestBody FeedbackSettingsRequest r){
    access.requireMutable(crateId,CrateMember.Role.OWNER);
    var c=rag.current(crateId);
    return rag.updateFeedback(crateId,r.enabled(),r.linkTtlHours()==null?c.getFeedbackLinkTtlHours():r.linkTtlHours(),r.retrievalEnabled(),r.maxPerDocument()==null?c.getFeedbackRetrievalMaxPerDocument():r.maxPerDocument(),r.enrichmentEnabled(),r.intervalHours()==null?c.getFeedbackEnrichmentIntervalHours():r.intervalHours(),r.minQuality()==null?c.getFeedbackEnrichmentMinQuality():r.minQuality(),r.minRelevance()==null?c.getFeedbackEnrichmentMinRelevance():r.minRelevance(),r.requiresApproval()==null?c.isFeedbackEnrichmentRequiresApproval():r.requiresApproval());
  }
  public record RagRequest(boolean strictGrounding,boolean allowClientHistory,boolean inlineCitations,
      boolean structuredSources,Boolean gradingEnabled,Boolean answerVerificationEnabled,String answerVerificationFailureAction,String retrievalMode,String retrievalStrategy,String propositionFailurePolicy,int sourceLimit,Boolean queryTransformationEnabled,java.util.List<String> queryTransformationStrategies,Boolean hydeEnabled,Boolean enrichmentEnabled,Integer enrichmentQuestions,Integer contextWindow,Boolean contextCompression,String contextHeaderVariant,Integer contextHeaderWords,
      Boolean imageIndexingEnabled,Boolean imageDescriptionEnabled,UUID imageVisionModelId,Integer imageMaxPerRun,Integer imageMaxBytes,Integer imageMinSize,String imageSkipPatterns,Double fusionVectorWeight,Boolean sendImagesToModel,Boolean includeImagesInAnswer,Boolean hierarchicalEnabled,Integer hierarchicalTopK,Boolean dartboardEnabled,Integer dartboardOversampling,Double dartboardRelevanceWeight,Double dartboardDiversityWeight,Double dartboardSigma,Boolean captionsEnabled,Boolean adaptiveRetrievalEnabled,Boolean graphExtractionEnabled,Boolean graphRetrievalEnabled,String graphSearchMode,Boolean allowClientTools,Integer indexingMaxParallelRequests){}
  public record ProviderView(boolean embeddingsEnabled,String embeddingProvider,String localModelId,
      String localRevision,String localDownloadUrl,String localCachePath,String localModelPath,
      String openaiBaseUrl,String openaiModel,int openaiDimensions,int openaiMaxInputCharacters,boolean embeddingAutomaticLimitRecovery,int embeddingEffectiveMaxInputCharacters,boolean rerankingEnabled,String rerankingProvider,int rerankingCandidateLimit,String rerankingLocalModelId,String rerankingLocalRevision,String rerankingLocalDownloadUrl,String rerankingLocalCachePath,String rerankingLocalModelPath,String rerankingCohereBaseUrl,String rerankingCohereModel,int rerankingCohereMaxInputCharacters,int rerankingCohereTimeoutSeconds,boolean answeringEnabled,
      String answeringBaseUrl,String answeringModel,UUID embeddingSharedModelId,UUID rerankingSharedModelId,UUID answeringSharedModelId){}
  /** Administrator-managed models this crate may select. Only id and name — never endpoints or keys. */
  public record SharedModelOptions(java.util.List<SharedModelService.Option> embedding,java.util.List<SharedModelService.Option> reranking,java.util.List<SharedModelService.Option> answer){}
}
