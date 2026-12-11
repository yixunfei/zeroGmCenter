package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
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
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.repo.ScheduledJobClaimRepository;
import com.gmweb.repo.ScheduledJobRepository;
import com.gmweb.repo.ScheduledJobRunRepository;
import com.gmweb.repo.ScheduledRunOnceEventRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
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

/**
 * H08 R4/D04: counterexamples for the four OPEN V03 findings. UNKNOWN-RESOLUTION-01 +
 * AUDIT-NOTIFY-01: the one-shot EXPORT wait alarms are claimed through the unique-keyed marker
 * (tenant + exact run + exact action), proven by two convergers racing inside the same wait
 * window before and past the threshold. P2-INTERLEAVE-EVIDENCE-01 gains the service-level N19
 * (dispatchDue entry, due-now) and N27 (service.cancelRun entry, independent participant)
 * orders. Every latch/barrier is bounded and released in finally; no stress loops.
 */
@SpringBootTest(properties = {
    "app.scheduler.enabled=false",
    "app.scheduler.recovery.enabled=false",
    "app.scheduler.recovery.child-unknown-after=2"
})
class ScheduledRecoveryRepairD04Test {
  @Autowired TenantRepository tenants;
  @Autowired ScheduledJobRepository jobs;
  @Autowired ScheduledJobRunRepository runs;
  @Autowired ScheduledJobClaimRepository claims;
  @Autowired QueryDefinitionRepository queryDefs;
  @Autowired CommandDefinitionRepository definitions;
  @Autowired OperationTaskRepository tasks;
  @Autowired AuditLogRepository auditLogs;
  @Autowired ScheduledRunOnceEventRepository onceEvents;
  @Autowired ScheduledJobService service;
  @SpyBean ScheduledRunProtocol protocol;
  @SpyBean RunOnceEventService onceEventClaims;
  @Autowired ExportJobRepository exportJobs;
  @Autowired ScheduledJobRecoveryService recovery;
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
    reset(protocol, onceEventClaims);
  }

  private ScheduledJob job(String type, String target, boolean enabled) {
    ScheduledJob j = new ScheduledJob();
    j.setTenantId(tenant);
    j.setJobKey("d04-" + UUID.randomUUID());
    j.setName("d04");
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
    d.setName("d04");
    d.setExecutorKind("OPERATION");
    d.setInputSchemaJson("{}");
    d.setTargetSpecJson("{\"kind\":\"ALL\"}");
    d.setStatus("PUBLISHED");
    d.setApprovalRequired(true);
    return definitions.saveAndFlush(d);
  }

  /** Exact-match filter: the repository LIKE must never decide cross-run assertions. */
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

  private ExportJob exportChild(ScheduledJobRun run, String status) {
    ExportJob child = new ExportJob();
    child.setTenantId(tenant);
    child.setQueryKey("players");
    child.setRequestedBy("d04-test");
    child.setStatus(status);
    child.setRequestKey(run.getIdempotencyKey());
    return exportJobs.saveAndFlush(child);
  }

  private ScheduledJobRun cancellingExportRun(int attemptCount) {
    ScheduledJob j = job("EXPORT", "players", false);
    ScheduledJobRun r = protocol.newRun(j, "d04-export-" + UUID.randomUUID(), "reviewer", "worker-a");
    r.setStatus(ScheduledJobRun.CANCELLING);
    r.setCancelling("stop export");
    r.setCancelRequested("stop export");
    r.setAttemptCount(attemptCount);
    r = runs.saveAndFlush(r);
    ExportJob child = exportChild(r, ExportJob.PENDING);
    r.setRelatedEntityType("EXPORT");
    r.setRelatedEntityId(child.getId());
    return runs.saveAndFlush(r);
  }

  /** Holds both racing convergers at the atomic claim, the linearization point under test. */
  private void barrierOnClaim(long runId, CyclicBarrier barrier, AtomicInteger hits) {
    doAnswer(inv -> {
      if (hits.incrementAndGet() <= 2) {
        try {
          barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
          throw new IllegalStateException("convergers did not meet at the claim", e);
        }
      }
      return inv.callRealMethod();
    }).when(onceEventClaims).claim(anyLong(), org.mockito.ArgumentMatchers.eq(runId),
        anyString(), anyString());
  }

  private Thread converger(long runId, AtomicReference<Throwable> error) {
    Thread t = new Thread(() -> {
      TenantContext.set(tenant);
      try {
        protocol.convergeCancelling(tenant, runId, "tester");
      } catch (Throwable e) {
        error.set(e);
      } finally {
        TenantContext.clear();
      }
    });
    t.start();
    return t;
  }

  // ---- UNKNOWN-RESOLUTION-01 + AUDIT-NOTIFY-01: atomic first occurrence -----------------------

  @Test
  void concurrentConvergersClaimExportWaitNoticeOnceThenEscalateOnceAfterThreshold() throws Exception {
    ScheduledJobRun r = cancellingExportRun(0);
    long childId = r.getRelatedEntityId();
    barrierOnClaim(r.getId(), new CyclicBarrier(2), new AtomicInteger());
    AtomicReference<Throwable> e1 = new AtomicReference<>();
    AtomicReference<Throwable> e2 = new AtomicReference<>();

    // Before the threshold: two convergers race inside the same wait window; exactly one
    // "cannot withdraw" notice may be recorded and sent for this run.
    Thread t1 = converger(r.getId(), e1);
    Thread t2 = converger(r.getId(), e2);
    t1.join(10000);
    t2.join(10000);
    assertThat(e1.get()).isNull();
    assertThat(e2.get()).isNull();
    List<AuditLog> noticeAudit = events("SCHED_EXPORT_WAIT_NOTICE", r.getId());
    assertThat(noticeAudit).hasSize(1);
    assertThat(noticeAudit.get(0).getDetail()).contains("cannot withdraw", "childId=" + childId);
    assertThat(events("SCHED_EXPORT_WAIT_ESCALATED", r.getId())).isEmpty();
    List<NotificationMessage> waitNotices = notices("SCHED_EXPORT_WAIT_NOTICE");
    assertThat(waitNotices).hasSize(1);
    assertThat(waitNotices.get(0).detail()).contains("cannot be withdrawn");

    // Past the threshold (the two racing renewals already counted): one durable escalation.
    protocol.convergeCancelling(tenant, r.getId(), "tester");
    List<AuditLog> escalations = events("SCHED_EXPORT_WAIT_ESCALATED", r.getId());
    assertThat(escalations).hasSize(1);
    assertThat(escalations.get(0).getDetail()).contains("not withdrawn", "childId=" + childId);
    assertThat(notices("SCHED_EXPORT_WAIT_ESCALATED")).hasSize(1);
    assertThat(onceEvents.findByTenantIdAndRunId(tenant, r.getId())).hasSize(2);

    // Bounded: a further pass repeats neither event.
    protocol.convergeCancelling(tenant, r.getId(), "tester");
    assertThat(events("SCHED_EXPORT_WAIT_NOTICE", r.getId())).hasSize(1);
    assertThat(events("SCHED_EXPORT_WAIT_ESCALATED", r.getId())).hasSize(1);
    assertThat(notices("SCHED_EXPORT_WAIT_NOTICE")).hasSize(1);
    assertThat(notices("SCHED_EXPORT_WAIT_ESCALATED")).hasSize(1);

    // The child later reaches its natural terminal state and T6-2 converges the run.
    ExportJob child = exportJobs.findById(childId).orElseThrow();
    child.setStatus(ExportJob.FAILED);
    exportJobs.saveAndFlush(child);
    ScheduledJobRun done = protocol.convergeCancelling(tenant, r.getId(), "tester");
    assertThat(done.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED_WITH_CHILD);
    assertThat(events("SCHED_CANCELLED_WITH_CHILD", r.getId())).hasSize(1);
  }

  @Test
  void concurrentConvergersPastThresholdClaimEscalationExactlyOnce() throws Exception {
    ScheduledJobRun r = cancellingExportRun(1); // attemptCount+1 reaches the threshold at once
    long childId = r.getRelatedEntityId();
    barrierOnClaim(r.getId(), new CyclicBarrier(2), new AtomicInteger());
    AtomicReference<Throwable> e1 = new AtomicReference<>();
    AtomicReference<Throwable> e2 = new AtomicReference<>();

    Thread t1 = converger(r.getId(), e1);
    Thread t2 = converger(r.getId(), e2);
    t1.join(10000);
    t2.join(10000);
    assertThat(e1.get()).isNull();
    assertThat(e2.get()).isNull();

    List<AuditLog> escalations = events("SCHED_EXPORT_WAIT_ESCALATED", r.getId());
    assertThat(escalations).hasSize(1);
    assertThat(escalations.get(0).getDetail()).contains("not withdrawn", "childId=" + childId);
    assertThat(events("SCHED_EXPORT_WAIT_NOTICE", r.getId())).hasSize(1);
    List<NotificationMessage> escalated = notices("SCHED_EXPORT_WAIT_ESCALATED");
    assertThat(escalated).hasSize(1);
    assertThat(escalated.get(0).detail()).contains("not withdrawn");
    assertThat(notices("SCHED_EXPORT_WAIT_NOTICE")).hasSize(1);
    assertThat(onceEvents.findByTenantIdAndRunId(tenant, r.getId())).hasSize(2);
    // The child is still active, so the row honestly stays CANCELLING.
    assertThat(runs.findById(r.getId()).orElseThrow().getStatus())
        .isEqualTo(ScheduledJobRun.CANCELLING);
  }

  // ---- P2-INTERLEAVE-EVIDENCE-01: N19/N27 at the real service entry ---------------------------

  @Test
  void dueNowEnabledJobIsClaimedFromDispatchDueWhileDisabledBeforeDueYieldsNoClaim() {
    // Positive control: a genuinely due, enabled job is claimed and executed through dispatchDue.
    String key = "d04-n19-on-" + UUID.randomUUID();
    publishedQuery(key);
    ScheduledJob on = job("QUERY_REFRESH", key, true);
    on.setNextRunAt(Instant.now().minusSeconds(5));
    on = jobs.saveAndFlush(on);
    Instant onDue = jobs.findById(on.getId()).orElseThrow().getNextRunAt();
    String onKey = "schedule:" + on.getId() + ":" + onDue.toEpochMilli();

    service.dispatchDue();

    ScheduledJobClaim claim = claims.findByTenantIdAndIdempotencyKey(tenant, onKey).orElseThrow();
    assertThat(claim.getState()).isEqualTo(ScheduledJobClaim.RUN_LINKED);
    assertThat(claim.getRunId()).isNotNull();
    ScheduledJobRun run = runs.findByTenantIdAndIdempotencyKey(tenant, onKey).orElseThrow();
    assertThat(run.getStatus()).isEqualTo(ScheduledJobRun.SUCCEEDED);
    assertThat(run.getFinishedAt()).isNotNull();

    // Counter order: the same due-now setup, disabled before the dispatch — the C1 CAS must not
    // fire at all, proving the disable (not a far-future due) is what blocks the claim.
    String offKey = "d04-n19-off-" + UUID.randomUUID();
    publishedQuery(offKey);
    ScheduledJob off = job("QUERY_REFRESH", offKey, true);
    off.setNextRunAt(Instant.now().minusSeconds(5));
    off = jobs.saveAndFlush(off);
    final long offId = off.getId();
    service.disable(offId, "operator");

    service.dispatchDue();

    assertThat(claims.findAll()).noneMatch(c -> c.getJobId().equals(offId));
    assertThat(runs.findAll()).noneMatch(r -> r.getJobId().equals(offId));
  }

  @Test
  void disableAfterC1CommittedThroughDispatchDueMarksClaimMissed() throws Exception {
    String key = "d04-n19-c1-" + UUID.randomUUID();
    publishedQuery(key);
    ScheduledJob j = job("QUERY_REFRESH", key, true);
    j.setNextRunAt(Instant.now().minusSeconds(5));
    j = jobs.saveAndFlush(j);
    final long jobId = j.getId();
    Instant due = jobs.findById(jobId).orElseThrow().getNextRunAt();
    String claimKey = "schedule:" + jobId + ":" + due.toEpochMilli();

    CountDownLatch c1Committed = new CountDownLatch(1);
    CountDownLatch releaseC2 = new CountDownLatch(1);
    doAnswer(inv -> {
      c1Committed.countDown();
      if (!releaseC2.await(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("C2 was not released in time");
      }
      return inv.callRealMethod();
    }).when(protocol).linkClaimedRun(
        any(ScheduledJob.class), anyString(), anyString(), anyString(), anyLong());

    AtomicReference<Throwable> dispatchError = new AtomicReference<>();
    Thread dispatcher = new Thread(() -> {
      try {
        service.dispatchDue();
      } catch (Throwable t) {
        dispatchError.set(t);
      }
    });
    dispatcher.start();
    try {
      // C1 committed through the real dispatchDue entry: the CLAIMED ledger row is visible.
      assertThat(c1Committed.await(5, TimeUnit.SECONDS)).isTrue();
      ScheduledJobClaim open = claims.findByTenantIdAndIdempotencyKey(tenant, claimKey).orElseThrow();
      assertThat(open.getState()).isEqualTo(ScheduledJobClaim.CLAIMED);
      assertThat(open.getRunId()).isNull();

      // The service-entry disable marks the open claim MISSED while C2 is still in flight.
      service.disable(jobId, "operator");
      ScheduledJobClaim missed = claims.findById(open.getId()).orElseThrow();
      assertThat(missed.getState()).isEqualTo(ScheduledJobClaim.MISSED);
      assertThat(missed.getRunId()).isNull();
      assertThat(auditLogs.search(tenant, null, "SCHED_RUN_MISSED", null, null, null))
          .anyMatch(a -> a.getDetail().contains(claimKey)
              && a.getDetail().contains("definition disabled"));

      releaseC2.countDown();
      dispatcher.join(5000);
      assertThat(dispatchError.get()).isNull();
      // The late C2 lost the link CAS; its run placeholder was rolled back and recorded.
      assertThat(runs.findByTenantIdAndIdempotencyKey(tenant, claimKey)).isEmpty();
      assertThat(auditLogs.search(tenant, null, "SCHED_C2_LATE_ROLLBACK", null, null, null))
          .anyMatch(a -> a.getDetail().contains("late C2"));
    } finally {
      releaseC2.countDown();
      dispatcher.join(1000);
    }
  }

  @Test
  void cancelViaServiceEntryBetweenProbeMissAndResubmitIsConsumedBySettle() throws Exception {
    // N27 at the real entry: an independent participant calls service.cancelRun after the
    // recovery probe missed the child and before the resubmit persists it.
    String commandKey = "d04-n27-" + UUID.randomUUID();
    publishedCommand(commandKey);
    ScheduledJob j = job("COMMAND", commandKey, false);
    ScheduledJobRun r = protocol.newRun(j, "d04-n27-key-" + UUID.randomUUID(), "reviewer", "worker-a");
    r.setStatus(ScheduledJobRun.SUBMITTING);
    r.setLeaseUntil(Instant.now().minusSeconds(10));
    r = runs.saveAndFlush(r);
    final long runId = r.getId();

    AtomicReference<Throwable> cancelError = new AtomicReference<>();
    protocol.setBeforeChildPersist(() -> {
      Thread canceller = new Thread(() -> {
        TenantContext.set(tenant);
        try {
          service.cancelRun(runId, "mid-flight stop", "operator-2");
        } catch (Throwable t) {
          cancelError.set(t);
        } finally {
          TenantContext.clear();
        }
      });
      canceller.start();
      try {
        canceller.join(5000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("cancel participant interrupted", e);
      }
      if (canceller.isAlive()) {
        throw new IllegalStateException("cancel participant did not finish in time");
      }
    });

    AtomicReference<Throwable> recoveryError = new AtomicReference<>();
    Thread recoveryThread = new Thread(() -> {
      try {
        recovery.recoverRun(tenant, runId);
      } catch (Throwable t) {
        recoveryError.set(t);
      }
    });
    recoveryThread.start();
    try {
      recoveryThread.join(10000);
    } finally {
      protocol.setBeforeChildPersist(null);
    }
    assertThat(recoveryError.get()).isNull();
    assertThat(cancelError.get()).isNull();

    // The intent entered through the real T6 chain (T6-i gate audit), SETTLE-CANCEL consumed it,
    // the single submitted child was cancelled, and T6-2 archived CANCELLED_WITH_CHILD.
    List<AuditLog> intents = events("SCHED_CANCEL_REQUESTED", runId);
    assertThat(intents).hasSize(1);
    assertThat(intents.get(0).getDetail()).contains("gate=T6-i", "mid-flight stop");
    ScheduledJobRun done = runs.findById(runId).orElseThrow();
    assertThat(done.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED_WITH_CHILD);
    assertThat(done.getCancelRequested()).isEqualTo("mid-flight stop");
    var submitted = tasks.findByTenantIdAndCommandKeyOrderByCreatedAtDesc(tenant, commandKey);
    assertThat(submitted).hasSize(1);
    assertThat(submitted.get(0).getStatus()).isEqualTo("CANCELLED");
    assertThat(events("SCHED_CANCELLED_WITH_CHILD", runId)).hasSize(1);
  }
}
