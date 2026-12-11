package com.gmweb.repo;

import com.gmweb.model.OperationTask;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.*;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OperationTaskRepository extends JpaRepository<OperationTask, Long> {
  Optional<OperationTask> findByTenantIdAndOperationId(Long tenantId, String operationId);

  Optional<OperationTask> findByTenantIdAndId(Long tenantId, Long id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select t from OperationTask t where t.tenantId = :tenant and t.id = :id and t.commandKey is not null")
  Optional<OperationTask> lockCommand(@Param("tenant") long tenantId, @Param("id") long id);

  Optional<OperationTask> findByTenantIdAndIdempotencyKey(Long tenantId, String key);

  List<OperationTask> findByTenantIdOrderByCreatedAtDesc(Long tenantId);

  List<OperationTask> findByTenantIdAndStatusOrderByCreatedAtDesc(Long tenantId, String status);

  List<OperationTask> findByTenantIdAndCommandKeyIsNotNullOrderByCreatedAtDesc(Long tenantId);
  List<OperationTask> findByTenantIdAndOperationIdAndCommandKeyIsNotNullOrderByIdDesc(Long tenantId, String operationId);
  List<OperationTask> findByTenantIdAndItemGrantBatchIdOrderByIdAsc(Long tenantId, Long batchId);

  List<OperationTask> findByTenantIdAndStatusAndCommandKeyIsNotNullOrderByCreatedAtDesc(Long tenantId, String status);

  List<OperationTask> findByTenantIdAndCommandKeyOrderByCreatedAtDesc(
      Long tenantId, String commandKey);

  List<OperationTask> findByStatus(String status);

  @Query("""
      select t.id as id, t.executorKind as executorKind, t.status as status, t.failedItems as failedItems,
             t.failureClass as failureClass, t.createdAt as createdAt, t.updatedAt as updatedAt
      from OperationTask t
      where t.tenantId = :tenant and t.gameId = :game and t.environmentId = :environment and t.zoneId is null
        and t.playerTargetDigest = :digest and t.commandKey is not null and (:before is null or t.id < :before)
        and (:kind is null or t.executorKind = :kind) and (:status is null or t.status = :status)
      order by t.id desc
      """)
  List<PlayerOperationRow> playerOperations(@Param("tenant") long tenant, @Param("game") long game,
      @Param("environment") long environment, @Param("digest") String digest, @Param("before") Long before,
      @Param("kind") String kind, @Param("status") String status, Pageable page);

  interface PlayerOperationRow {
    Long getId();
    String getExecutorKind();
    String getStatus();
    int getFailedItems();
    String getFailureClass();
    Instant getCreatedAt();
    Instant getUpdatedAt();
  }

  long countByTenantIdAndStatusIn(Long tenantId, Collection<String> statuses);

  /** Queued and due work, including tasks whose lease expired and must be recovered. */
  @Query(
      """
      select t from OperationTask t
      where t.status = 'QUEUED' and t.commandKey is not null
        and (t.nextAttemptAt is null or t.nextAttemptAt <= :now)
        and (t.leaseUntil is null or t.leaseUntil <= :now)
      order by t.id
      """)
  List<OperationTask> findDispatchable(@Param("now") Instant now);

  @org.springframework.data.jpa.repository.Modifying
  @org.springframework.transaction.annotation.Transactional
  @Query(
      """
      update OperationTask t
      set t.leaseUntil = :lease, t.workerId = :worker, t.status = 'RUNNING',
          t.attemptCount = t.attemptCount + 1, t.updatedAt = :now
      where t.id = :id and t.status = 'QUEUED' and t.commandKey is not null
        and (t.nextAttemptAt is null or t.nextAttemptAt <= :now)
        and (t.leaseUntil is null or t.leaseUntil <= :now)
      """)
  int claim(
      @Param("id") Long id,
      @Param("worker") String worker,
      @Param("lease") Instant lease,
      @Param("now") Instant now);

  /** Tasks whose lease expired while RUNNING: the worker died and the task must be recovered. */
  @Query(
      "select t from OperationTask t where t.status = 'RUNNING' and t.commandKey is not null and t.leaseUntil is not null and"
          + " t.leaseUntil <= :now order by t.id")
  List<OperationTask> findExpiredLeases(@Param("now") Instant now);
}
