package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import com.gmweb.model.AuditLog;
import com.gmweb.model.ExportJob;
import com.gmweb.model.QueryDefinition;
import com.gmweb.model.ScheduledJob;
import com.gmweb.model.ScheduledJobRun;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.repo.ScheduledJobRepository;
import com.gmweb.repo.ScheduledJobRunRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.security.TenantContext;
import java.util.List;
import java.util.UUID;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;

@SpringBootTest(properties = {
    "app.scheduler.enabled=false",
    "app.scheduler.recovery.enabled=false",
    "app.scheduler.recovery.child-unknown-after=5"
})
class ScheduledRecoveryReviewV03Test {
  @Autowired TenantRepository tenants;
  @Autowired ScheduledJobRepository jobs;
  @Autowired ScheduledJobRunRepository runs;
  @Autowired ExportJobRepository exports;
  @Autowired QueryDefinitionRepository queryDefs;
  @Autowired AuditLogRepository auditLogs;
  @Autowired AuditService audit;
  @SpyBean ScheduledRunProtocol protocol;
  @Autowired ScheduledJobService service;
  @Autowired ScheduledJobRecoveryService recovery;
  @MockBean com.gmweb.notification.NotificationService notifications;

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void anotherRunWhoseIdContainsThisIdMustNotSuppressExportWaitNotice() {
    long tenant = tenants.findByTenantKey("default").orElseThrow().getId();
    TenantContext.set(tenant);
    ScheduledJob job = new ScheduledJob();
    job.setTenantId(tenant);
    job.setJobKey("v03-wait-" + UUID.randomUUID());
    job.setName("v03 wait");
    job.setTaskType("EXPORT");
    job.setTargetRef("players");
    job.setCronExpression("0 0 9 * * *");
    job.setTimezone("UTC");
    job.setEnabled(false);
    job.setStatus(ScheduledJob.DISABLED);
    job.setCreatedBy("reviewer");
    job = jobs.saveAndFlush(job);

    ScheduledJobRun run = protocol.newRun(job, "v03-run-" + UUID.randomUUID(), "reviewer", "worker-a");
    run.setStatus(ScheduledJobRun.CANCELLING);
    run = runs.saveAndFlush(run);
    ExportJob child = new ExportJob();
    child.setTenantId(tenant);
    child.setQueryKey("players");
    child.setRequestedBy("reviewer");
    child.setStatus(ExportJob.PENDING);
    child.setRequestKey(run.getIdempotencyKey());
    child = exports.saveAndFlush(child);
    run.setRelatedEntityType("EXPORT");
    run.setRelatedEntityId(child.getId());
    runs.saveAndFlush(run);

    String target = "scheduled-job-run:" + run.getId();
    audit.record("reviewer", "SCHED_EXPORT_WAIT_NOTICE", target + "3", "other run");
    assertThat(audit.search(null, "SCHED_EXPORT_WAIT_NOTICE", target, null, null))
        .anyMatch(log -> (target + "3").equals(log.getTarget()));

    protocol.convergeCancelling(tenant, run.getId(), "reviewer");

    List<AuditLog> ownNotices = auditLogs.search(
        tenant, null, "SCHED_EXPORT_WAIT_NOTICE", target, null, null).stream()
        .filter(log -> target.equals(log.getTarget()))
        .toList();
    assertThat(ownNotices).hasSize(1);
  }

  @Test
  void staleWorkerBeforeSubmitGateMustBeRecordedAsFenced() throws Exception {
    long tenant = tenants.findByTenantKey("default").orElseThrow().getId();
    TenantContext.set(tenant);
    String key = "v03-refresh-" + UUID.randomUUID();
    QueryDefinition query = new QueryDefinition();
    query.setTenantId(tenant);
    query.setQueryKey(key);
    query.setName(key);
    query.setSourceRef("players");
    query.setDefinitionJson("{\"fields\":[\"id\"]}");
    query.setStatus("PUBLISHED");
    queryDefs.saveAndFlush(query);
    ScheduledJob job = new ScheduledJob();
    job.setTenantId(tenant);
    job.setJobKey("v03-fence-" + UUID.randomUUID());
    job.setName("v03 fence");
    job.setTaskType("QUERY_REFRESH");
    job.setTargetRef(key);
    job.setCronExpression("0 0 9 * * *");
    job.setTimezone("UTC");
    job.setEnabled(true);
    job.setStatus(ScheduledJob.ACTIVE);
    job.setCreatedBy("reviewer");
    long jobId = jobs.saveAndFlush(job).getId();

    CountDownLatch atGate = new CountDownLatch(1);
    CountDownLatch releaseWorker = new CountDownLatch(1);
    doAnswer(inv -> {
      atGate.countDown();
      if (!releaseWorker.await(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("worker was not released");
      }
      return inv.callRealMethod();
    }).when(protocol).executeRun(any(ScheduledJob.class), anyLong(), eq(1L));
    AtomicReference<Throwable> workerError = new AtomicReference<>();
    Thread worker = new Thread(() -> {
      TenantContext.set(tenant);
      try {
        service.trigger(jobId, "worker-a");
      } catch (Throwable error) {
        workerError.set(error);
      } finally {
        TenantContext.clear();
      }
    });
    worker.start();
    try {
      assertThat(atGate.await(5, TimeUnit.SECONDS)).isTrue();
      ScheduledJobRun paused = runs.findByTenantIdAndJobIdOrderByCreatedAtDesc(tenant, jobId).get(0);
      assertThat(paused.getStatus()).isEqualTo(ScheduledJobRun.RUNNING);
      paused.setLeaseUntil(Instant.now().minusSeconds(5));
      runs.saveAndFlush(paused);
      assertThat(recovery.recoverRun(tenant, paused.getId())).isEqualTo(1);
      assertThat(runs.findById(paused.getId()).orElseThrow().getFinishedAt()).isNotNull();
      releaseWorker.countDown();
      worker.join(5000);
      assertThat(workerError.get()).isNull();
      String target = "scheduled-job-run:" + paused.getId();
      List<AuditLog> fenced = auditLogs.search(
          tenant, null, "SCHED_FENCED_DROP", target, null, null).stream()
          .filter(log -> target.equals(log.getTarget()))
          .toList();
      assertThat(fenced).isNotEmpty();
    } finally {
      releaseWorker.countDown();
      worker.join(1000);
    }
  }
}
