package tech.wenisch.contextcrate.repository;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import tech.wenisch.contextcrate.domain.PipelineTypes.*;
import tech.wenisch.contextcrate.domain.PipelineWorkItem;

public interface PipelineWorkItemRepository extends JpaRepository<PipelineWorkItem, UUID> {
  interface StageStatusCount {
    WorkStage getStage();
    WorkStatus getStatus();
    long getTotal();
  }
  boolean existsByStageAndIdempotencyKey(WorkStage stage, String idempotencyKey);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "select w from PipelineWorkItem w where w.stage=:stage and ((w.status in :ready and"
          + " w.availableAt<=:now) or (w.status=:processing and w.leaseUntil<:now)) order by"
          + " w.priority desc,w.createdAt")
  List<PipelineWorkItem> claimable(
      @Param("stage") WorkStage stage,
      @Param("ready") List<WorkStatus> ready,
      @Param("processing") WorkStatus processing,
      @Param("now") Instant now,
      Pageable pageable);

  @Modifying
  @Query("update PipelineWorkItem w set w.leaseUntil=:until where w.id in :ids and w.status=:processing")
  int renewLeases(@Param("ids") Collection<UUID> ids, @Param("processing") WorkStatus processing,
      @Param("until") Instant until);

  long countByStageAndStatus(WorkStage stage, WorkStatus status);

  long countByCorrelationIdAndStatusIn(UUID correlationId, List<WorkStatus> statuses);

  long countByCorrelationIdAndStatus(UUID correlationId, WorkStatus status);

  long countByCorrelationIdAndStatusAndStageNotIn(
      UUID correlationId, WorkStatus status, Collection<WorkStage> stages);

  List<PipelineWorkItem> findTop100ByCorrelationIdOrderByUpdatedAtDesc(UUID correlationId);
  List<PipelineWorkItem> findByCrateIdAndCorrelationIdInOrderByUpdatedAtDesc(
      UUID crateId, Collection<UUID> correlationIds);

  List<PipelineWorkItem> findTop100ByStatusOrderByUpdatedAtDesc(WorkStatus status);

  long countByCrateIdAndStatusIn(UUID crateId, Collection<WorkStatus> statuses);

  @Query("select w.stage as stage, w.status as status, count(w) as total from PipelineWorkItem w where w.crateId=:crateId group by w.stage,w.status")
  List<StageStatusCount> countsByCrate(@Param("crateId") UUID crateId);

  long deleteByCrateId(UUID crateId);
}
