package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.model.AuditLog;
import com.gmweb.model.CommandDefinition;
import com.gmweb.model.ExportJob;
import com.gmweb.model.QueryDefinition;
import com.gmweb.model.ScheduledJob;
import com.gmweb.model.ScheduledJobClaim;
import com.gmweb.model.ScheduledJobRun;
import com.gmweb.notification.NotificationMessage;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.repo.CommandDefinitionRepository;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.IdempotencyRecordRepository;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.repo.ScheduledJobClaimRepository;
import com.gmweb.repo.ScheduledJobRepository;
import com.gmweb.repo.ScheduledJobRunRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * H08 R3/D03: targeted red/green evidence for the five OPEN review findings.
 * REFRESH-RECOVERY (terminal timestamp on the winning CAS), UNKNOWN-RESOLUTION (bounded EXPORT
 * wait escalation plus a manual resolution path), AUDIT-NOTIFY (classified rejection audit and
 * the immediate "cannot withdraw" wait notice), FINISH-FENCING (the finishing token is the one
 * the caller holds, proven through a controlled A/B interleave from the service entry) and
 * P2-INTERLEAVE-EVIDENCE (a real unique-constraint conflict between the recovery INSERT and the
 * late worker commit, plus the service-entry N19/N27 orders). Every latch is bounded and
 * released in finally; there are no stress loops.
 */
@SpringBootTest(properties = {
    "app.scheduler.enabled=false",
    "app.scheduler.recovery.enabled=false",
    "app.scheduler.recovery.child-unknown-after=2"
})
class ScheduledRecoveryRepairD03Test {
  @Autowired TenantRepository tenants;
  @Autowired ScheduledJobRepository jobs;
  @SpyBean ScheduledJobRunRepository runs;
  @Autowired ScheduledJobClaimRepository claims;
  @Autowired QueryDefinitionRepository queryDefs;
  @Autowired CommandDefinitionRepository definitions;
  @Autowired OperationTaskRepository tasks;
  @Autowired IdempotencyRecordRepository records;
  @Autowired ExportJobRepository exportJobs;
  @Autowired AuditLogRepository auditLogs;
  @Autowired ScheduledJobService service;
  @Autowired ScheduledRunProtocol protocol;
  @Autowired ScheduledJobRecoveryService recovery;
  @Autowired CommandEngineService commands;
  @Autowired PlatformTransactionManager txm;
  @SpyBean QueryEngineService queries;
  @MockBean com.gmweb.notification.NotificationService notifications;
  @MockBean com.gmweb.security.AuthorizationService authorization;

  private long tenant;

  @BeforeEach
  void setup() {
    tenant = tenants.findByTenantKey("default").orElseThrow().getId();
    TenantContext.set(tenant);
    when(authorization.has(any(), anyString())).thenReturn(true);
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
    protocol.setBeforeChildPersist(null);
  }

  private ScheduledJob job(String type, String target, boolean enabled) {
    ScheduledJob j = new ScheduledJob();
    j.setTenantId(tenant);
    j.setJobKey("d03-" + UUID.randomUUID());
    j.setName("d03");
    j.setTaskType(type);
    j.setTargetRef(target);
    j.setCronExpression("0 0 9 * * *");
    j.setTimezone("UTC");
    j.setEnabled(enabled);
    j.setStatus(enabled ? ScheduledJob.ACTIVE : ScheduledJob.DISABLED);
    j.setCreatedBy("reviewer");
    return jobs.saveAndFlush(j);
  }

  private void publishedQuery(String key) {
    QueryDefinition q = new QueryDefinition();
    q.setTenantId(tenant);
    q.setQueryKey(key);
    q.setName(key);
    q.setSourceRef("players");
    q.setDefinitionJson("{\"fields\":[\"id\"]}");
    q.setStatus("PUBLISHED");
    queryDefs.saveAndFlush(q);
  }

  private CommandDefinition publishedCommand(String key) {
    CommandDefinition d = new CommandDefinition();
    d.setTenantId(tenant);
    d.setCommandKey(key);
    d.setName("d03");
    d.setExecutorKind("OPERATION");
    d.setInputSchemaJson("{}");
    d.setTargetSpecJson("{\"kind\":\"ALL\"}");
    d.setStatus("PUBLISHED");
    d.setApprovalRequired(true);
    return definitions.saveAndFlush(d);
  }

  /** The target filter is exact: the repository like-match on the target must not bleed across run ids. */
  private List<AuditLog> events(String action, long runId) {
    String target = "scheduled-job-run:" + runId;
    return auditLogs.search(tenant, null, action, target, null, null).stream()
        .filter(a -> target.equals(a.getTarget()))
        .toList();
  }

  private List<NotificationMessage> notices(String event) {
    ArgumentCaptor<NotificationMessage> captor = ArgumentCaptor.forClass(NotificationMessage.class);
    verify(notifications, atLeast(0)).notify(captor.capture());
    return captor.getAllValues().stream().filter(m -> event.equals(m.event())).toList();
  }

  private ScheduledJobRun submittingRun(ScheduledJob j, String idem, String cancelIntent) {
    ScheduledJobRun r = protocol.newRun(j, idem, "reviewer", "worker-a");
    r.setStatus(ScheduledJobRun.SUBMITTING);
    r.setCancelRequested(cancelIntent);
    r.setLeaseUntil(Instant.now().minusSeconds(5));
    return runs.saveAndFlush(r);
  }

  // ---- REFRESH-RECOVERY-01 -----------------------------------------------------------------------

  @Test
  void recoveredRefreshSuccessReachesSucceededWithFinishedAtAndDoesNotRepeatWork() {
    String key = "d03-refresh-" + UUID.randomUUID();
    publishedQuery(key);
    ScheduledJob j = job("QUERY_REFRESH", key, true);
    ScheduledJobRun r = submittingRun(j, "d03-refresh-run-" + UUID.randomUUID(), null);

    assertThat(recovery.recoverRun(tenant, r.getId())).isEqualTo(1);

    ScheduledJobRun after = runs.findById(r.getId()).orElseThrow();
    assertThat(after.getStatus()).isEqualTo(ScheduledJobRun.SUCCEEDED);
    assertThat(after.getFinishedAt()).isNotNull();
    assertThat(after.getFencingToken()).isEqualTo(2L);
    assertThat(after.getSubmitStartedAt()).isNull();
    // The new owner executed the refresh exactly once; no side effect was repeated.
    verify(queries, times(1)).runPublished(eq(key), any());
    // A stale token cannot settle the terminal row, and the terminal row is never recovered again.
    assertThat(runs.settleQueryRefresh(r.getId(), tenant, 1L, ScheduledJobRun.FAILED, "stale",
        Instant.now())).isZero();
    assertThat(recovery.recoverRun(tenant, r.getId())).isZero();
    verify(queries, times(1)).runPublished(eq(key), any());
  }

  @Test
  void recoveredExplicitRejectionWritesFailedWithFinishedAtAndClassifiedAudit() {
    ScheduledJob j = job("COMMAND", "missing-cmd-" + UUID.randomUUID(), true);
    ScheduledJobRun r = submittingRun(j, "d03-reject-" + UUID.randomUUID(), null);

    assertThat(recovery.recoverRun(tenant, r.getId())).isEqualTo(1);

    ScheduledJobRun after = runs.findById(r.getId()).orElseThrow();
    assertThat(after.getStatus()).isEqualTo(ScheduledJobRun.FAILED);
    assertThat(after.getFinishedAt()).isNotNull();
    assertThat(after.getFencingToken()).isEqualTo(2L);
    List<AuditLog> rejects = events("SCHED_RECOVERY_REJECT", r.getId());
    assertThat(rejects).hasSize(1);
    assertThat(rejects.get(0).getDetail()).contains("class=IllegalArgumentException");
  }

  // ---- FINISH-FENCING-01 -------------------------------------------------------------------------

  @Test
  void staleWorkerCannotBorrowFreshTokenForFinishTimestamp() throws Exception {
    String key = "d03-fence-" + UUID.randomUUID();
    publishedQuery(key);
    ScheduledJob j = job("QUERY_REFRESH", key, true);
    CountDownLatch aInQuery = new CountDownLatch(1);
    CountDownLatch releaseA = new CountDownLatch(1);
    AtomicInteger queryEntries = new AtomicInteger();
    doAnswer(inv -> {
      if (queryEntries.incrementAndGet() == 1) {
        aInQuery.countDown();
        if (!releaseA.await(5, TimeUnit.SECONDS)) {
          throw new IllegalStateException("stale worker was not released in time");
        }
      }
      return inv.callRealMethod();
    }).when(queries).runPublished(anyString(), any());

    AtomicReference<Throwable> workerError = new AtomicReference<>();
    Thread workerA = new Thread(() -> {
      TenantContext.set(tenant);
      try {
        service.trigger(j.getId(), "worker-a");
      } catch (Throwable t) {
        workerError.set(t);
      } finally {
        TenantContext.clear();
      }
    });
    workerA.start();
    try {
      // A holds token=1 and is paused inside its external work (past T2-i0).
      assertThat(aInQuery.await(5, TimeUnit.SECONDS)).isTrue();
      ScheduledJobRun paused =
          runs.findByTenantIdAndJobIdOrderByCreatedAtDesc(tenant, j.getId()).get(0);
      assertThat(paused.getStatus()).isEqualTo(ScheduledJobRun.SUBMITTING);
      paused.setLeaseUntil(Instant.now().minusSeconds(5));
      runs.saveAndFlush(paused);

      // B reclaims (token=2) and lands the SUCCEEDED terminal state with its own timestamp.
      assertThat(recovery.recoverRun(tenant, paused.getId())).isEqualTo(1);
      ScheduledJobRun afterB = runs.findById(paused.getId()).orElseThrow();
      assertThat(afterB.getStatus()).isEqualTo(ScheduledJobRun.SUCCEEDED);
      assertThat(afterB.getFinishedAt()).isNotNull();
      Instant finishedByB = afterB.getFinishedAt();

      releaseA.countDown();
      workerA.join(5000);
      assertThat(workerError.get()).isNull();

      // A's late finish used the token A actually holds; it never borrowed B's token=2.
      verify(runs).markFinished(eq(paused.getId()), eq(tenant), eq(1L), any(), any());
      verify(runs, never()).markFinished(eq(paused.getId()), eq(tenant), eq(2L), any(), any());
      ScheduledJobRun finalRun = runs.findById(paused.getId()).orElseThrow();
      assertThat(finalRun.getStatus()).isEqualTo(ScheduledJobRun.SUCCEEDED);
      assertThat(finalRun.getFinishedAt()).isEqualTo(finishedByB);
      // A's genuine loss of ownership was recorded at its refused SETTLE, not at markFinished.
      assertThat(events("SCHED_FENCED_DROP", paused.getId()))
          .anyMatch(a -> a.getDetail().contains("statement=settleQueryRefresh"));
    } finally {
      releaseA.countDown();
      workerA.join(1000);
    }
  }

  // ---- P2-INTERLEAVE-EVIDENCE-01 -----------------------------------------------------------------

  @Test
  void realUniqueConstraintConflictDuringRecoveryReprobesOnce() throws Exception {
    String commandKey = "d03-p2-" + UUID.randomUUID();
    publishedCommand(commandKey);
    ScheduledJob j = job("COMMAND", commandKey, false);
    String idem = "d03-p2-key-" + UUID.randomUUID();
    ScheduledJobRun r = submittingRun(j, idem, "stop");

    CountDownLatch workerInserted = new CountDownLatch(1);
    CountDownLatch recoveryReadyToInsert = new CountDownLatch(1);
    AtomicReference<Throwable> workerError = new AtomicReference<>();
    AtomicReference<Throwable> recoveryError = new AtomicReference<>();
    // The recovery thread announces itself right before its child INSERT, so the worker can
    // commit while that INSERT is waiting on the worker's uncommitted unique key.
    protocol.setBeforeChildPersist(recoveryReadyToInsert::countDown);

    Thread workerA = new Thread(() -> {
      TenantContext.set(tenant);
      try {
        new TransactionTemplate(txm).executeWithoutResult(s -> {
          commands.submit(commandKey, Map.of(), idem, true, "worker-a", true);
          workerInserted.countDown();
          try {
            if (!recoveryReadyToInsert.await(5, TimeUnit.SECONDS)) {
              throw new IllegalStateException("recovery thread never reached its insert");
            }
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
          }
          // Bounded deterministic gap: the recovery INSERT (a few local calls after the hook)
          // must already be waiting on this transaction's uncommitted key before the commit.
          try {
            Thread.sleep(150);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
      } catch (Throwable t) {
        workerError.set(t);
      } finally {
        TenantContext.clear();
      }
    });
    workerA.start();
    try {
      assertThat(workerInserted.await(5, TimeUnit.SECONDS)).isTrue();
      Thread recoveryThread = new Thread(() -> {
        TenantContext.set(tenant);
        try {
          recovery.recoverRun(tenant, r.getId());
        } catch (Throwable t) {
          recoveryError.set(t);
        } finally {
          TenantContext.clear();
        }
      });
      recoveryThread.start();
      assertThat(recoveryReadyToInsert.await(5, TimeUnit.SECONDS)).isTrue();
      workerA.join(5000);
      recoveryThread.join(10000);
      assertThat(workerError.get()).isNull();
      assertThat(recoveryError.get()).isNull();
    } finally {
      protocol.setBeforeChildPersist(null);
      recoveryReadyToInsert.countDown();
      workerA.join(1000);
    }

    // P2 branch: the recovery INSERT lost to the unique constraint, reprobed in a fresh
    // transaction and reused the worker's committed child.
    List<AuditLog> resubmits = events("SCHED_RECOVERY_RESUBMIT", r.getId());
    assertThat(resubmits).hasSize(1);
    assertThat(resubmits.get(0).getDetail()).contains("path=P2-conflict-reuse");
    ScheduledJobRun after = runs.findById(r.getId()).orElseThrow();
    assertThat(after.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED_WITH_CHILD);
    assertThat(after.getFencingToken()).isEqualTo(2L);
    assertThat(after.getOwnerId()).startsWith("recovery:");
    assertThat(after.getCancelling()).isEqualTo("stop");
    assertThat(tasks.findByTenantIdAndCommandKeyOrderByCreatedAtDesc(tenant, commandKey)).hasSize(1);
    assertThat(records.findByTenantIdAndIdempotencyKey(tenant, tenant + ":" + idem)).isPresent();
    Long childId = after.getRelatedEntityId();
    assertThat(tasks.findById(childId).orElseThrow().getStatus()).isEqualTo("CANCELLED");
    assertThat(events("SCHED_CANCELLED_WITH_CHILD", r.getId())).hasSize(1);
  }

  @Test
  void intentArrivingAtServiceEntryDuringRecoveryIsConsumedBySettleCancel() throws Exception {
    String commandKey = "d03-n27-" + UUID.randomUUID();
    publishedCommand(commandKey);
    ScheduledJob j = job("COMMAND", commandKey, false);
    ScheduledJobRun r = submittingRun(j, "d03-n27-key-" + UUID.randomUUID(), null);
    // N27 at the service entry: the intent lands after the probe miss and before the resubmit.
    protocol.setBeforeChildPersist(() ->
        assertThat(runs.writeCancelIntent(r.getId(), tenant, "mid-flight stop")).isEqualTo(1));

    Thread recoveryThread = new Thread(() -> {
      TenantContext.set(tenant);
      try {
        recovery.recoverRun(tenant, r.getId());
      } finally {
        TenantContext.clear();
      }
    });
    recoveryThread.start();
    recoveryThread.join(10000);

    ScheduledJobRun after = runs.findById(r.getId()).orElseThrow();
    assertThat(after.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED_WITH_CHILD);
    assertThat(after.getCancelling()).isEqualTo("mid-flight stop");
    assertThat(after.getCancelRequested()).isEqualTo("mid-flight stop");
    assertThat(tasks.findById(after.getRelatedEntityId()).orElseThrow().getStatus())
        .isEqualTo("CANCELLED");
    assertThat(events("SCHED_CANCELLED_WITH_CHILD", r.getId())).hasSize(1);
  }

  @Test
  void disabledBeforeC1YieldsNoClaimWhileDisableAfterC1MarksMissed() {
    // Order 1: the definition is disabled before C1 — the claim CAS cannot fire at all.
    ScheduledJob off = job("QUERY_REFRESH", "players", true);
    off.setNextRunAt(Instant.now().plusSeconds(3600));
    off = jobs.saveAndFlush(off);
    final long offId = off.getId();
    service.disable(offId, "operator");
    service.dispatchDue();
    assertThat(claims.findAll()).noneMatch(c -> c.getJobId().equals(offId));

    // Order 2: C1 commits first, then the service-entry disable marks the open claim MISSED.
    ScheduledJob on = job("QUERY_REFRESH", "players", true);
    on.setNextRunAt(Instant.now().plusSeconds(3600));
    on = jobs.saveAndFlush(on);
    Instant due = jobs.findById(on.getId()).orElseThrow().getNextRunAt();
    String key = "schedule:" + on.getId() + ":" + due.toEpochMilli();
    var claim = protocol.claimWithLedger(
        on, due, Instant.now().plusSeconds(7200), "worker-a", key);
    assertThat(claim).isPresent();

    service.disable(on.getId(), "operator");

    ScheduledJobClaim missed = claims.findById(claim.get().getId()).orElseThrow();
    assertThat(missed.getState()).isEqualTo(ScheduledJobClaim.MISSED);
    assertThat(missed.getRunId()).isNull();
    assertThat(auditLogs.search(tenant, null, "SCHED_RUN_MISSED", null, null, null))
        .anyMatch(a -> a.getDetail().contains(key) && a.getDetail().contains("definition disabled"));
  }

  // ---- UNKNOWN-RESOLUTION-01 + AUDIT-NOTIFY-01 ---------------------------------------------------

  private ExportJob exportChild(ScheduledJobRun run, String status) {
    ExportJob child = new ExportJob();
    child.setTenantId(tenant);
    child.setQueryKey("players");
    child.setRequestedBy("h08-test");
    child.setStatus(status);
    child.setRequestKey(run.getIdempotencyKey());
    return exportJobs.saveAndFlush(child);
  }

  @Test
  void exportWaitNoticesOnceEscalatesOnceAndManualResolutionConverges() {
    ScheduledJob j = job("EXPORT", "players", false);
    ScheduledJobRun r = protocol.newRun(j, "d03-export-" + UUID.randomUUID(), "reviewer", "worker-a");
    r.setStatus(ScheduledJobRun.SUBMITTED);
    r = runs.saveAndFlush(r);
    ExportJob child = exportChild(r, ExportJob.PENDING);
    r.setRelatedEntityType("EXPORT");
    r.setRelatedEntityId(child.getId());
    runs.saveAndFlush(r);

    // First wait: the operator is told immediately that the child cannot be withdrawn.
    assertThat(protocol.cancelRun(tenant, r.getId(), "stop export", "tester").getStatus())
        .isEqualTo(ScheduledJobRun.CANCELLING);
    List<AuditLog> firstNotice = events("SCHED_EXPORT_WAIT_NOTICE", r.getId());
    assertThat(firstNotice).hasSize(1);
    assertThat(firstNotice.get(0).getDetail()).contains("cannot withdraw", "childId=" + child.getId());
    assertThat(events("SCHED_EXPORT_WAIT_ESCALATED", r.getId())).isEmpty();
    List<NotificationMessage> waitNotices = notices("SCHED_EXPORT_WAIT_NOTICE");
    assertThat(waitNotices).hasSize(1);
    assertThat(waitNotices.get(0).detail()).contains("cannot be withdrawn");

    // Past the threshold: one durable escalation, and the lease is renewed so the row is not
    // re-reclaimed just to repeat the same alarm.
    protocol.convergeCancelling(tenant, r.getId(), "tester");
    List<AuditLog> escalations = events("SCHED_EXPORT_WAIT_ESCALATED", r.getId());
    assertThat(escalations).hasSize(1);
    assertThat(escalations.get(0).getDetail()).contains("not withdrawn", "childId=" + child.getId());
    assertThat(notices("SCHED_EXPORT_WAIT_ESCALATED")).hasSize(1);
    ScheduledJobRun still = runs.findById(r.getId()).orElseThrow();
    assertThat(still.getStatus()).isEqualTo(ScheduledJobRun.CANCELLING);
    assertThat(still.getLeaseUntil()).isAfter(Instant.now());

    // A third pass must not repeat either event: the alarms are bounded, not unbounded.
    protocol.convergeCancelling(tenant, r.getId(), "tester");
    assertThat(events("SCHED_EXPORT_WAIT_ESCALATED", r.getId())).hasSize(1);
    assertThat(events("SCHED_EXPORT_WAIT_NOTICE", r.getId())).hasSize(1);
    assertThat(notices("SCHED_EXPORT_WAIT_ESCALATED")).hasSize(1);
    assertThat(notices("SCHED_EXPORT_WAIT_NOTICE")).hasSize(1);

    // The child later reaches a natural terminal state; the manual path converges via T6-2 only.
    child.setStatus(ExportJob.FAILED);
    exportJobs.saveAndFlush(child);
    ScheduledJobRun resolved = service.resolveExportWait(r.getId(), "operator-7", "checked export ledger");
    assertThat(resolved.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED_WITH_CHILD);
    List<AuditLog> manual = events("SCHED_MANUAL_EXPORT_WAIT", r.getId());
    assertThat(manual).hasSize(1);
    assertThat(manual.get(0).getDetail())
        .contains("actor=operator-7", "reason=checked export ledger",
            "anchor=EXPORT:" + child.getId() + ":FAILURE");
    assertThat(events("SCHED_CANCELLED_WITH_CHILD", r.getId())).hasSize(1);
  }

  @Test
  void manualExportWaitStaysUnresolvedWhileChildIsStillActive() {
    ScheduledJob j = job("EXPORT", "players", false);
    ScheduledJobRun r = protocol.newRun(j, "d03-export-open-" + UUID.randomUUID(), "reviewer", "worker-a");
    r.setStatus(ScheduledJobRun.SUBMITTED);
    r = runs.saveAndFlush(r);
    ExportJob child = exportChild(r, ExportJob.PENDING);
    r.setRelatedEntityType("EXPORT");
    r.setRelatedEntityId(child.getId());
    runs.saveAndFlush(r);
    protocol.cancelRun(tenant, r.getId(), "stop export", "tester");

    ScheduledJobRun kept = service.resolveExportWait(r.getId(), "operator-9", "ledger check inconclusive");

    assertThat(kept.getStatus()).isEqualTo(ScheduledJobRun.CANCELLING);
    List<AuditLog> manual = events("SCHED_MANUAL_EXPORT_WAIT", r.getId());
    assertThat(manual).hasSize(1);
    assertThat(manual.get(0).getDetail())
        .contains("actor=operator-9", "reason=ledger check inconclusive",
            "anchor=EXPORT:" + child.getId() + ":ACTIVE", "outcome=STILL_CANCELLING");
  }

  @Test
  void manualExportWaitRejectsInvalidRequests() {
    ScheduledJob j = job("EXPORT", "players", false);
    ScheduledJobRun unknown = protocol.newRun(j, "d03-export-unk-" + UUID.randomUUID(), "reviewer", "worker-a");
    unknown.setStatus(ScheduledJobRun.UNKNOWN);
    unknown = runs.saveAndFlush(unknown);
    final long unknownId = unknown.getId();
    assertThatThrownBy(() -> service.resolveExportWait(unknownId, "op", "reason"))
        .isInstanceOf(OperationConflictException.class);

    ScheduledJobRun noChild = protocol.newRun(j, "d03-export-nochild-" + UUID.randomUUID(), "reviewer", "worker-a");
    noChild.setStatus(ScheduledJobRun.CANCELLING);
    noChild = runs.saveAndFlush(noChild);
    final long noChildId = noChild.getId();
    assertThatThrownBy(() -> service.resolveExportWait(noChildId, "op", "reason"))
        .isInstanceOf(OperationConflictException.class);

    ScheduledJobRun waiting = protocol.newRun(j, "d03-export-wait-" + UUID.randomUUID(), "reviewer", "worker-a");
    waiting.setStatus(ScheduledJobRun.SUBMITTED);
    waiting = runs.saveAndFlush(waiting);
    ExportJob child = exportChild(waiting, ExportJob.PENDING);
    waiting.setRelatedEntityType("EXPORT");
    waiting.setRelatedEntityId(child.getId());
    runs.saveAndFlush(waiting);
    final long waitingId = waiting.getId();
    protocol.cancelRun(tenant, waitingId, "stop export", "tester");
    assertThatThrownBy(() -> service.resolveExportWait(waitingId, "op", " "))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.resolveExportWait(waitingId, " ", "reason"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(events("SCHED_MANUAL_EXPORT_WAIT", waitingId)).isEmpty();
  }
}
