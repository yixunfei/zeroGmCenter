package com.gmweb;

import static org.assertj.core.api.Assertions.*;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import com.gmweb.service.CommandTaskTransitions;
import com.gmweb.service.ExportJobService;
import com.gmweb.service.LegacyExportDownloadPreparationService;
import com.gmweb.service.OperationExecutor;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

@SpringBootTest(properties = "app.platform.worker.fixed-delay-ms=3600000")
class BackgroundJobPersistenceTest {
  @Autowired TenantQuotaRepository quotas;
  @Autowired com.gmweb.service.DailyExportQuota dailyQuota;
  @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
  @Autowired TenantRepository tenants;
  @Autowired OperationTaskRepository tasks;
  @Autowired ExportJobRepository exports;
  @Autowired ExportJobService exportService;
  @Autowired com.gmweb.service.CommandEngineService commandService;
  @Autowired CommandTaskTransitions transitions;
  @org.springframework.boot.test.mock.mockito.MockBean com.gmweb.service.CommandTaskAccess commandAccess;
  @Autowired AuditLogRepository audits;
  @Autowired CommandDefinitionRepository definitions;
  @Autowired IdempotencyRecordRepository records;
  private long tenant;

  @BeforeEach
  void setup() {
    tenant = tenants.findByTenantKey("default").orElseThrow().getId();
    TenantContext.set(tenant);
    var authentication = new UsernamePasswordAuthenticationToken("test", null, java.util.List.of());
    authentication.setDetails(tenant);
    SecurityContextHolder.getContext().setAuthentication(authentication);
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  @Test
  void concurrentCommandSubmissionCommitsOnlyOneTask() throws Exception {
    CommandDefinition definition = new CommandDefinition();
    definition.setTenantId(tenant);
    definition.setCommandKey("review.concurrent");
    definition.setName("concurrency test");
    definition.setExecutorKind("OPERATION");
    definition.setInputSchemaJson("{}");
    definition.setTargetSpecJson("{\"kind\":\"ALL\"}");
    definition.setStatus("PUBLISHED");
    definition.setApprovalRequired(true);
    definition = definitions.saveAndFlush(definition);
    var executor = Executors.newFixedThreadPool(2);
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    Callable<Long> submit =
        () -> {
          TenantContext.set(tenant);
          try {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
            return commandService
                .submit("review.concurrent", java.util.Map.of(), "review-concurrent", true, "test")
                .getId();
          } catch (org.springframework.dao.DataIntegrityViolationException conflict) {
            // The losing transaction rolls back its task and reports HTTP 409 at the API boundary.
            return null;
          } finally {
            TenantContext.clear();
          }
        };
    try {
      var first = executor.submit(submit);
      var second = executor.submit(submit);
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      Long firstId = first.get(10, TimeUnit.SECONDS);
      Long secondId = second.get(10, TimeUnit.SECONDS);
      assertThat(firstId != null || secondId != null).isTrue();
      var stored =
          tasks.findByTenantIdAndCommandKeyOrderByCreatedAtDesc(tenant, "review.concurrent");
      assertThat(stored).hasSize(1);
      assertThat(
              commandService
                  .submit(
                      "review.concurrent", java.util.Map.of(), "review-concurrent", true, "test")
                  .getId())
          .isEqualTo(stored.get(0).getId());
    } finally {
      start.countDown();
      executor.shutdownNow();
      records
          .findByTenantIdAndIdempotencyKey(tenant, tenant + ":review-concurrent")
          .ifPresent(records::delete);
      tasks.deleteAll(
          tasks.findByTenantIdAndCommandKeyOrderByCreatedAtDesc(tenant, "review.concurrent"));
      definitions.deleteById(definition.getId());
    }
  }

  @Test
  void competingReservationsCannotExceedQuotaOrLoseUsage() throws Exception {
    Tenant isolated = new Tenant();
    isolated.setTenantKey("quota-" + java.util.UUID.randomUUID());
    isolated.setName("Concurrent quota test");
    long quotaTenant = tenants.saveAndFlush(isolated).getId();
    String day = com.gmweb.service.DailyExportQuota.today();
    TenantQuota quota = new TenantQuota();
    quota.setTenantId(quotaTenant);
    quota.setQuotaKey("export_rows_per_day");
    quota.setLimitValue(10);
    quota = quotas.saveAndFlush(quota);
    var executor = Executors.newFixedThreadPool(2);
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    Callable<Integer> reserve =
        () -> {
          ready.countDown();
          if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
          try {
            dailyQuota.reserve(quotaTenant, day, 7);
            return 1;
          } catch (IllegalStateException exhausted) {
            assertThat(exhausted).hasMessageContaining("额度");
            return 0;
          }
        };
    try {
      var first = executor.submit(reserve);
      var second = executor.submit(reserve);
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      assertThat(first.get(10, TimeUnit.SECONDS) + second.get(10, TimeUnit.SECONDS)).isEqualTo(1);
      assertThat(quotas.findById(quota.getId()).orElseThrow().getUsedValue()).isEqualTo(7);
      assertThat(quotas.exportUsage(quotaTenant, day)).isEqualTo(7);
      dailyQuota.release(quotaTenant, day, 7);
      assertThat(quotas.exportUsage(quotaTenant, day)).isZero();
      assertThat(quotas.findById(quota.getId()).orElseThrow().getUsedValue()).isZero();
    } finally {
      start.countDown();
      executor.shutdownNow();
      quotas.deleteById(quota.getId());
      jdbc.update("delete from dataset_export_usage where tenant_id=?", quotaTenant);
      tenants.deleteById(quotaTenant);
    }
  }

  @Test
  void claimDurablyMarksRunningBeforeAnyRemoteExecution() {
    OperationTask task = newCommand(OperationTask.QUEUED);
    try {
      assertThat(
              tasks.claim(task.getId(), "worker-a", Instant.now().plusSeconds(120), Instant.now()))
          .isEqualTo(1);
      assertThat(tasks.findById(task.getId()).orElseThrow().getStatus()).isEqualTo("RUNNING");
      assertThat(tasks.findById(task.getId()).orElseThrow().getAttemptCount()).isEqualTo(1);
      assertThatThrownBy(() -> commandService.cancel(task.getId(), "withdraw", "test"))
          .isInstanceOf(OperationConflictException.class);
      assertThat(
              tasks.claim(
                  task.getId(),
                  "worker-b",
                  Instant.now().plusSeconds(360),
                  Instant.now().plusSeconds(240)))
          .isZero();
    } finally {
      tasks.deleteById(task.getId());
    }
  }

  @Test
  void rejectingExpiredDownloadsPersistsExpirationDespiteTheException() {
    ExportJob job = new ExportJob();
    job.setTenantId(tenant);
    job.setQueryKey("unused");
    job.setRequestedBy("test");
    job.setFormat("CSV");
    job.setStatus(ExportJob.SUCCEEDED);
    job.setDownloadToken("expired-persistence-test");
    job.setTokenExpiresAt(Instant.now().minusSeconds(60));
    job = exports.saveAndFlush(job);
    long id = job.getId();
    try {
      assertThat(TenantContext.get()).isEqualTo(tenant);
      assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
      assertThat(SecurityContextHolder.getContext().getAuthentication().getDetails())
          .isEqualTo(tenant);
      assertThatThrownBy(() -> exportService.download("expired-persistence-test"))
          .isInstanceOf(LegacyExportDownloadPreparationService.TokenExpired.class);
      assertThat(exports.findById(id).orElseThrow().getStatus()).isEqualTo(ExportJob.EXPIRED);
      job.setStatus(ExportJob.SUCCEEDED);
      exports.saveAndFlush(job);
      assertThatThrownBy(() -> exportService.content(id))
          .isInstanceOf(LegacyExportDownloadPreparationService.TokenExpired.class);
      assertThat(exports.findById(id).orElseThrow().getStatus()).isEqualTo(ExportJob.EXPIRED);
    } finally {
      exports.deleteById(id);
    }
  }

  @Test
  void concurrentApprovalsWriteOneDecisionAndCannotReopenCancellation() throws Exception {
    OperationTask command = newCommand(OperationTask.PENDING_APPROVAL);
    var executor = Executors.newFixedThreadPool(2);
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    try {
      Future<OperationTask> approve = executor.submit(() -> decide(command.getId(), true, ready, start));
      Future<OperationTask> reject = executor.submit(() -> decide(command.getId(), false, ready, start));
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      String result = approve.get(10, TimeUnit.SECONDS).getStatus();
      assertThat(reject.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(result);
      assertThat(decisionActions(command)).containsExactly(result.equals(OperationTask.QUEUED) ? "COMMAND_APPROVED" : "COMMAND_REJECTED");
      assertThat(commandService.cancel(command.getId(), "withdraw", "test").getStatus()).isEqualTo(OperationTask.CANCELLED);
      Instant now = Instant.now();
      assertThat(tasks.claim(command.getId(), "worker", now.plusSeconds(120), now)).isZero();
      assertThat(commandService.approve(command.getId(), true, null, "reviewer").getStatus()).isEqualTo(OperationTask.CANCELLED);
      assertThat(decisionActions(command)).hasSize(1);
    } finally {
      start.countDown();
      executor.shutdownNow();
      tasks.deleteById(command.getId());
    }
  }

  @Test
  void recoveryFencesLateReceiptsAndCanOnlyRecordOneAudit() {
    OperationTask command = newCommand(OperationTask.QUEUED);
    try {
      Instant now = Instant.now();
      assertThat(tasks.claim(command.getId(), "old-worker", now.minusSeconds(1), now.minusSeconds(120))).isEqualTo(1);
      OperationTask attempt = tasks.findById(command.getId()).orElseThrow();
      assertThat(transitions.recover(attempt)).isTrue();
      assertThat(transitions.recover(attempt)).isFalse();
      var settlement = transitions.settleExecution(attempt, new OperationExecutor.ExecutionResult(1, 0, "late response"));
      assertThat(settlement.applied()).isFalse();
      OperationTask late = settlement.task();
      assertThat(late.getStatus()).isEqualTo(OperationTask.MANUAL_REVIEW);
      assertThat(late.getSucceededItems()).isZero();
      assertThat(late.getWorkerId()).isNull();
      assertThat(audits.findByTenantIdOrderByCreatedAtDesc(tenant).stream()
          .filter(event -> command.getCommandKey().equals(event.getTarget())).map(AuditLog::getAction))
          .containsExactly("COMMAND_RECOVERED");
    } finally {
      tasks.deleteById(command.getId());
    }
  }

  @Test
  void aRetryableAttemptIsOnlyClaimableOnceItsBackoffIsDue() {
    OperationTask command = newCommand(OperationTask.QUEUED);
    try {
      Instant now = Instant.now();
      assertThat(tasks.claim(command.getId(), "worker", now.plusSeconds(120), now)).isEqualTo(1);
      OperationTask attempt = tasks.findById(command.getId()).orElseThrow();
      var failure = transitions.fail(attempt, "RETRYABLE", "unavailable");
      assertThat(failure.applied()).isTrue();
      OperationTask failed = failure.task();
      assertThat(failed.getStatus()).isEqualTo(OperationTask.QUEUED);
      assertThat(tasks.claim(command.getId(), "worker", now.plusSeconds(120), now)).isZero();
      Instant due = failed.getNextAttemptAt().plusSeconds(1);
      assertThat(tasks.claim(command.getId(), "worker", due.plusSeconds(120), due)).isEqualTo(1);
      var stale = transitions.fail(attempt, "UNKNOWN", "old response");
      assertThat(stale.applied()).isFalse();
      OperationTask late = stale.task();
      assertThat(late.getStatus()).isEqualTo(OperationTask.RUNNING);
      assertThat(late.getAttemptCount()).isEqualTo(2);
    } finally {
      tasks.deleteById(command.getId());
    }
  }

  private OperationTask newCommand(String status) {
    OperationTask task = new OperationTask();
    task.setTenantId(tenant);
    task.setOperationKind("test");
    task.setCommandKey("review." + java.util.UUID.randomUUID());
    task.setStatus(status);
    task.setOperatorName("test");
    return tasks.saveAndFlush(task);
  }

  private OperationTask decide(long id, boolean approve, CountDownLatch ready, CountDownLatch start) throws Exception {
    TenantContext.set(tenant);
    try {
      ready.countDown();
      if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
      return commandService.approve(id, approve, "reason", approve ? "approver" : "rejector");
    } finally {
      TenantContext.clear();
    }
  }

  private java.util.List<String> decisionActions(OperationTask command) {
    return audits.findByTenantIdOrderByCreatedAtDesc(tenant).stream()
        .filter(event -> command.getCommandKey().equals(event.getTarget()))
        .map(AuditLog::getAction).filter(action -> action.equals("COMMAND_APPROVED") || action.equals("COMMAND_REJECTED"))
        .toList();
  }
}
