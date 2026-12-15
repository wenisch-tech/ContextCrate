package tech.wenisch.contextcrate.service;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tech.wenisch.contextcrate.domain.AuditLog;
import tech.wenisch.contextcrate.domain.PipelineTypes.RunStatus;
import tech.wenisch.contextcrate.index.SearchIndex;
import tech.wenisch.contextcrate.repository.AuditLogRepository;
import tech.wenisch.contextcrate.repository.IngestionRunRepository;
import tech.wenisch.contextcrate.storage.ArtifactStore;

/**
 * Deletes ingestion jobs and sources together with everything their runs ingested: documents, chunks,
 * search index entries, stored artifacts and run bookkeeping. A job or source with a running or paused
 * run is refused; cancel the run first.
 */
@Service
public class IngestionDeletionService {
  private static final Logger log = LoggerFactory.getLogger(IngestionDeletionService.class);
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transaction;
  private final IngestionRunRepository runs;
  private final SearchIndex index;
  private final ArtifactStore artifacts;
  private final AuditLogRepository audits;
  private final IngestionService ingestion;

  public IngestionDeletionService(JdbcTemplate jdbc, TransactionTemplate transaction, IngestionRunRepository runs,
      SearchIndex index, ArtifactStore artifacts, AuditLogRepository audits, IngestionService ingestion) {
    this.jdbc = jdbc; this.transaction = transaction; this.runs = runs; this.index = index;
    this.artifacts = artifacts; this.audits = audits; this.ingestion = ingestion;
  }

  public void deleteJob(UUID crateId, UUID sourceId, UUID jobId) {
    var job = ingestion.requireJob(crateId, sourceId, jobId);
    var jobRuns = jdbc.queryForList("select id from ingestion_run where crate_id = ? and ingestion_job_id = ?",
        UUID.class, crateId, jobId);
    requireIdle(crateId, jobRuns);
    removeContent(crateId, jobRuns);
    transaction.executeWithoutResult(s -> {
      purgeRows(crateId, jobRuns);
      jdbc.update("delete from ingestion_job where id = ? and crate_id = ?", jobId, crateId);
    });
    audits.save(new AuditLog(crateId, actor(), "INGESTION_JOB_DELETED", jobId.toString(),
        "Deleted ingestion job " + job.getName()));
  }

  public void deleteSource(UUID crateId, UUID sourceId) {
    var source = ingestion.requireSource(crateId, sourceId);
    var sourceRuns = jdbc.queryForList("select id from ingestion_run where crate_id = ? and source_id = ?",
        UUID.class, crateId, sourceId);
    requireIdle(crateId, sourceRuns);
    removeContent(crateId, sourceRuns);
    transaction.executeWithoutResult(s -> {
      purgeRows(crateId, sourceRuns);
      // Documents of the source whose run no longer exists cannot occur (foreign key), but versions are keyed by source.
      jdbc.update("delete from content_hit where crate_id = ? and source_id = ?", crateId, sourceId);
      jdbc.update("delete from ingestion_job where crate_id = ? and source_id = ?", crateId, sourceId);
      jdbc.update("delete from source where id = ? and crate_id = ?", sourceId, crateId);
    });
    audits.save(new AuditLog(crateId, actor(), "SOURCE_DELETED", sourceId.toString(),
        "Deleted source " + source.getName()));
  }

  private void requireIdle(UUID crateId, List<UUID> runIds) {
    for (UUID id : runIds) {
      var run = runs.findByIdAndCrateId(id, crateId).orElse(null);
      if (run != null && (run.getStatus() == RunStatus.RUNNING || run.getStatus() == RunStatus.PAUSED))
        throw new IllegalStateException("A run is still active. Cancel it before deleting.");
    }
  }

  /** Index entries and stored files first: if either fails nothing relational is gone and the delete can be retried. */
  private void removeContent(UUID crateId, List<UUID> runIds) {
    for (UUID runId : runIds) {
      for (UUID doc : jdbc.queryForList("select id from normalized_document where crate_id = ? and run_id = ?",
          UUID.class, crateId, runId)) {
        try { index.delete(crateId, doc); }
        catch (Exception e) { throw new IllegalStateException("Removing a document from the search index failed: " + e.getMessage(), e); }
      }
      List<String> keys = new java.util.ArrayList<>(jdbc.queryForList(
          "select artifact_key from acquisition_record where crate_id = ? and run_id = ? and artifact_key is not null",
          String.class, crateId, runId));
      keys.addAll(jdbc.queryForList("select artifact_key from document_image where crate_id = ? and run_id = ? and artifact_key is not null",
          String.class, crateId, runId));
      for (String key : keys) {
        try { artifacts.delete(key); } catch (Exception e) { log.warn("Could not delete artifact {}: {}", key, e.toString()); }
      }
    }
  }

  private void purgeRows(UUID crateId, List<UUID> runIds) {
    for (UUID runId : runIds) {
      String docs = "(select id from normalized_document where crate_id = ? and run_id = ?)";
      jdbc.update("delete from graph_entity_chunk where crate_id = ? and chunk_id in (select id from document_chunk where document_id in " + docs + ")",
          crateId, crateId, runId);
      jdbc.update("delete from content_hit where crate_id = ? and document_id in " + docs, crateId, crateId, runId);
      jdbc.update("delete from extraction_result where crate_id = ? and run_id = ?", crateId, runId);
      jdbc.update("delete from document_image where crate_id = ? and run_id = ?", crateId, runId);
      jdbc.update("delete from document_chunk where document_id in " + docs, crateId, runId);
      jdbc.update("delete from normalized_document where crate_id = ? and run_id = ?", crateId, runId);
      jdbc.update("delete from acquisition_record where crate_id = ? and run_id = ?", crateId, runId);
      jdbc.update("delete from source_item where crate_id = ? and run_id = ?", crateId, runId);
      jdbc.update("delete from pipeline_work_item where crate_id = ? and correlation_id = ?", crateId, runId);
      jdbc.update("delete from ingestion_run where id = ? and crate_id = ?", runId, crateId);
    }
  }

  private static String actor() {
    var a = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
    return a == null ? "system" : a.getName();
  }
}
