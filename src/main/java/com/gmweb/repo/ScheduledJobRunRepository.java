package com.gmweb.repo;

import com.gmweb.model.ScheduledJobRun;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ScheduledJobRunRepository extends JpaRepository<ScheduledJobRun, Long> {
  List<ScheduledJobRun> findByTenantIdAndJobIdOrderByCreatedAtDesc(Long tenantId, Long jobId);
  Optional<ScheduledJobRun> findByTenantIdAndIdempotencyKey(Long tenantId, String idempotencyKey);
  Optional<ScheduledJobRun> findByTenantIdAndId(Long tenantId, Long id);

  @Query("select r from ScheduledJobRun r where r.status not in :terminal and r.leaseUntil is not null and r.leaseUntil < :now")
  List<ScheduledJobRun> findExpiredLeases(@Param("terminal") Set<String> terminal, @Param("now") Instant now);

  // T2-i0: the only gate that opens the side-effect window. Already-SUBMITTING rows stay open.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'SUBMITTING', r.submitStartedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.fencingToken = :tok "
      + "and (r.status = 'RUNNING' or r.status = 'SUBMITTING')")
  int openSubmit(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok, @Param("now") Instant now);

  // SETTLE-OK: settle with child, only when no cancel intent is persisted.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'SUBMITTED', r.relatedEntityType = :ct, r.relatedEntityId = :cid "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'SUBMITTING' and r.fencingToken = :tok "
      + "and r.relatedEntityId is null and r.cancelRequested is null")
  int settleOk(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("ct") String ct, @Param("cid") Long cid);

  // SETTLE-CANCEL (T6-1R): settle consumed by a persisted cancel intent; child lands atomically.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'CANCELLING', r.cancelling = r.cancelRequested, "
      + "r.relatedEntityType = :ct, r.relatedEntityId = :cid "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'SUBMITTING' and r.fencingToken = :tok "
      + "and r.cancelRequested is not null")
  int settleCancel(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("ct") String ct, @Param("cid") Long cid);

  // SETTLE-FAIL: explicit business rejection, only when no cancel intent is persisted.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'FAILED', r.errorSummary = :error, r.submitStartedAt = null, r.finishedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'SUBMITTING' and r.fencingToken = :tok "
      + "and r.cancelRequested is null")
  int settleFail(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("error") String error, @Param("now") Instant now);

  // SETTLE-CANCEL-NOCHILD: explicit business rejection consumed by a persisted cancel intent.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'CANCELLING', r.cancelling = r.cancelRequested, r.submitStartedAt = null "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'SUBMITTING' and r.fencingToken = :tok "
      + "and r.cancelRequested is not null")
  int settleCancelNoChild(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok);

  // QUERY_REFRESH direct terminal write (R4 T2-②'): refused while a cancel intent is persisted.
  // The winning writer records the terminal timestamp; no later borrowed-token write is needed.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = :outcome, r.errorSummary = :error, r.submitStartedAt = null, r.finishedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'SUBMITTING' and r.fencingToken = :tok "
      + "and r.cancelRequested is null")
  int settleQueryRefresh(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("outcome") String outcome, @Param("error") String error, @Param("now") Instant now);

  // T6-1: cancel wins only while the submit gate is still closed.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'CANCELLING', r.cancelling = :reason "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'RUNNING' and r.fencingToken = :tok")
  int cancelFromRunning(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("reason") String reason);

  // T6-i: the user cancel intent gate. Never a worker write permission; SUBMITTING rows only.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.cancelRequested = :reason "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'SUBMITTING'")
  int writeCancelIntent(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("reason") String reason);

  // T6-1': cancel a run whose child is already settled.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'CANCELLING', r.cancelling = :reason "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'SUBMITTED' and r.fencingToken = :tok")
  int cancelFromSubmitted(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("reason") String reason);

  // T6-2 (no child): CANCELLING converges to CANCELLED only.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'CANCELLED', r.finishedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'CANCELLING' and r.fencingToken = :tok "
      + "and r.relatedEntityId is null")
  int settleCancelled(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("now") Instant now);

  // T6-2 (with child): CANCELLING converges to CANCELLED_WITH_CHILD only.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'CANCELLED_WITH_CHILD', r.finishedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'CANCELLING' and r.fencingToken = :tok "
      + "and r.relatedEntityId = :childId")
  int settleCancelledWithChild(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("childId") Long childId, @Param("now") Instant now);

  // T3: child success settles only SUBMITTED rows; CANCELLING/terminal rows reject late callbacks.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'SUCCEEDED', r.resultSummary = :summary, r.finishedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'SUBMITTED' and r.fencingToken = :tok "
      + "and r.relatedEntityId = :childId")
  int completeSuccess(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("childId") Long childId, @Param("summary") String summary, @Param("now") Instant now);

  // T4: child failure settles only SUBMITTED rows.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'FAILED', r.errorSummary = :summary, r.finishedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'SUBMITTED' and r.fencingToken = :tok "
      + "and r.relatedEntityId = :childId")
  int completeFailure(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("childId") Long childId, @Param("summary") String summary, @Param("now") Instant now);

  // T5: expired RUNNING without side effects; the proof lives in the predicate.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'FAILED', r.errorSummary = :error, r.finishedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'RUNNING' and r.fencingToken = :tok "
      + "and r.relatedEntityId is null and r.submitStartedAt is null")
  int failBeforeSubmit(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("error") String error, @Param("now") Instant now);

  // T9: SUBMITTED rows whose child outcome is undecidable.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'UNKNOWN', r.errorSummary = :error, r.finishedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'SUBMITTED' and r.fencingToken = :tok "
      + "and r.relatedEntityId = :childId")
  int markUnknown(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("childId") Long childId, @Param("error") String error, @Param("now") Instant now);

  // T9R: cancel-aware safe-terminal exception after P5 threshold exhaustion; intent is preserved.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = 'UNKNOWN', "
      + "r.errorSummary = concat('recovery inconclusive; cancel_requested=', coalesce(r.cancelRequested, '<none>')), "
      + "r.finishedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'SUBMITTING' and r.fencingToken = :tok")
  int markUnknownFromSubmitting(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("now") Instant now);

  // reclaim: fencing token increments; stale-token writes then update 0 rows.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.ownerId = :owner, r.leaseUntil = :lease, r.fencingToken = r.fencingToken + 1 "
      + "where r.id = :runId and r.tenantId = :tenant and r.leaseUntil < :now and r.status not in :terminal")
  int reclaim(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("owner") String owner,
      @Param("lease") Instant lease, @Param("now") Instant now, @Param("terminal") Set<String> terminal);

  // renew: only the current owner/token holder may extend the lease.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.leaseUntil = :lease, r.attemptCount = r.attemptCount + 1 "
      + "where r.id = :runId and r.tenantId = :tenant and r.ownerId = :owner and r.fencingToken = :tok "
      + "and r.status not in :terminal")
  int renew(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("owner") String owner,
      @Param("tok") long tok, @Param("lease") Instant lease, @Param("terminal") Set<String> terminal);

  // Terminal timestamp of the writer that just won the terminal CAS. Stale tokens update 0 rows.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.finishedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.fencingToken = :tok "
      + "and r.status in :terminal and r.finishedAt is null")
  int markFinished(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("now") Instant now, @Param("terminal") Set<String> terminal);

  // T8': manual resolution of UNKNOWN only. Automatic paths never call this.
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJobRun r set r.status = :outcome, r.errorSummary = :reason, r.finishedAt = :now "
      + "where r.id = :runId and r.tenantId = :tenant and r.status = 'UNKNOWN' and r.fencingToken = :tok")
  int resolveUnknown(@Param("runId") Long runId, @Param("tenant") Long tenant, @Param("tok") long tok,
      @Param("outcome") String outcome, @Param("reason") String reason, @Param("now") Instant now);
}
