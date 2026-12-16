package tech.wenisch.contextcrate.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tech.wenisch.contextcrate.config.*;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.index.SearchIndex;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.answer.RagSettingsService;

@Service
public class IndexRebuildService {
  private final NormalizedDocumentRepository documents;private final DocumentChunkRepository chunks;
  private final SearchIndex index;private final CrateRepository crates;
  private final CrateIndexGenerationRepository generations;private final RuntimeProviderSettings providers;
  private final TransactionTemplate transactions;
  private final RetrievalPreparationService retrieval;
  private final RagSettingsService rag;
  private final ConcurrentHashMap<UUID,ReentrantLock> locks=new ConcurrentHashMap<>();
  public IndexRebuildService(NormalizedDocumentRepository documents,DocumentChunkRepository chunks,
      SearchIndex index,CrateRepository crates,CrateIndexGenerationRepository generations,
      RuntimeProviderSettings providers,PlatformTransactionManager transactionManager,RetrievalPreparationService retrieval,RagSettingsService rag){
    this.documents=documents;this.chunks=chunks;this.index=index;this.crates=crates;
    this.generations=generations;this.providers=providers;
    this.retrieval=retrieval;
    this.rag=rag;
    this.transactions=new TransactionTemplate(transactionManager);
  }

  @Async public void rebuildAsync(UUID crateId){try{rebuild(crateId);}catch(Exception ignored){}}

  public long rebuild(UUID crateId)throws Exception{
    var lock=locks.computeIfAbsent(crateId,ignored->new ReentrantLock());
    lock.lock();
    try{return rebuildLocked(crateId);}
    finally {lock.unlock();if(!lock.hasQueuedThreads())locks.remove(crateId,lock);}
  }

  private long rebuildLocked(UUID crateId)throws Exception{
    Crate crate=crates.findById(crateId).orElseThrow();crate.requireActive();
    int generation=generations.findTopByCrateIdOrderByGenerationDesc(crateId)
        .map(g->g.getGeneration()+1).orElse(1);
    var embedding=providers.effectiveEmbedding(crateId);
    var ragSettings=rag.current(crateId);var answer=providers.effectiveAnswer(crateId);
    var record=generations.save(new CrateIndexGeneration(crateId,generation,
        fingerprint(embedding.toString()+":"+ragSettings.getRetrievalStrategy()+":"+ragSettings.getPropositionFailurePolicy()+(ContextHeaderService.enabled(ragSettings.getContextHeaderVariant())?":header:"+ragSettings.getContextHeaderVariant()+":"+ragSettings.getContextHeaderWords()+":"+answer.baseUrl()+":"+answer.model():"")+(ragSettings.isEnrichmentEnabled()?":enrich:"+ragSettings.getEnrichmentQuestions()+":"+answer.baseUrl()+":"+answer.model():"")+(ragSettings.isCaptionsEnabled()?":captions:"+CaptionService.PROMPT_VERSION+":"+answer.baseUrl()+":"+answer.model():"")+(ragSettings.isGraphExtractionEnabled()?":graph:"+tech.wenisch.contextcrate.graph.GraphExtractionService.PROMPT_VERSION+":"+answer.baseUrl()+":"+answer.model():"")+(ragSettings.isHierarchicalEnabled()?":hier:"+SectionSummaryService.SECTION_DEPTH+":"+answer.baseUrl()+":"+answer.model():"")+":"+("proposition".equals(ragSettings.getRetrievalStrategy())?answer.baseUrl()+":"+answer.model():"")),embedding.provider()+":"+embedding.localModelId()+":"+embedding.openaiModel(),
        embedding.openaiDimensions()));
    long count=0;var written=new java.util.ArrayList<UUID>();
    try(var ignored=CrateContext.use(crateId)){
      for(var document:documents.findByCrateIdAndCurrentVersionTrue(crateId)){
        index.upsertGeneration(crateId,generation,document,
            retrieval.prepare(crateId,document,chunks.findByDocumentIdOrderByOrdinal(document.getId())));count++;written.add(document.getId());
      }
      index.commitGeneration(crateId,generation);
      long finalCount=count;
      transactions.executeWithoutResult(status->{
        for(var document:documents.findByCrateIdAndCurrentVersionTrue(crateId)){
          document.indexed();documents.save(document);
        }
        for(var active:generations.findByCrateIdAndStatus(crateId,CrateIndexGeneration.Status.ACTIVE)){
          active.retire();generations.save(active);
        }
        record.activate(finalCount);generations.save(record);
        crate.activateGeneration(generation);crates.save(crate);
      });
      // Deletions during the rebuild only reached the old generation; repeat them on the one that is active now.
      for(UUID id:written)if(!documents.findById(id).map(d->d.isCurrentVersion()).orElse(false))index.delete(crateId,id);
      return count;
    }catch(Exception e){
      transactions.executeWithoutResult(status->{record.fail(e);generations.save(record);});
      try{index.deleteGeneration(crateId,generation);}catch(Exception ignored){}
      throw e;
    }
  }

  private static String fingerprint(Object value)throws Exception{
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
        .digest(value.toString().getBytes(StandardCharsets.UTF_8)));
  }
}
