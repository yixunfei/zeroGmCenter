package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.model.AuditLog;
import com.gmweb.model.CommandDefinition;
import com.gmweb.model.ExportJob;
import com.gmweb.model.OperationTask;
import com.gmweb.model.QueryDefinition;
import com.gmweb.model.ScheduledJob;
import com.gmweb.model.ScheduledJobClaim;
import com.gmweb.model.ScheduledJobRun;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

/**
 * H08 R4 adjudication protocol tests (N15-N20, N24-N29 plus the T6-i/SETTLE-OK linearization
 * orders, stale-token fencing, P5 UNKNOWN intent preservation and T3/T4 refusal of CANCELLING).
 * Every test asserts durable run state, child/key singletons, owner/token, audit events and the
 * final state — never just method returns.
 */
@SpringBootTest(properties = {"app.scheduler.enabled=false", "app.scheduler.recovery.enabled=false",
    "app.platform.query.approval-threshold-rows=0"})
class ScheduledJobRecoveryProtocolTest {
  @Autowired TenantRepository tenants;
  @Autowired ScheduledJobRepository jobs;
  @Autowired ScheduledJobRunRepository runs;
  @Autowired ScheduledJobClaimRepository claims;
  @Autowired ScheduledRunProtocol protocol;
  @Autowired ScheduledJobRecoveryService recovery;
  @Autowired CommandEngineService commandService;
  @Autowired CommandDefinitionRepository definitions;
  @Autowired OperationTaskRepository tasks;
  @Autowired IdempotencyRecordRepository records;
  @Autowired ExportJobRepository exportJobs;
  @Autowired QueryDefinitionRepository queryDefinitions;
  @Autowired AuditLogRepository auditLogs;
  // No seeded users exist in test migrations; the execution-policy permission lookups are
  // stubbed open here. What these tests pin down is the adjudication protocol, not RBAC.
  @MockBean com.gmweb.security.AuthorizationService authorization;

  private long tenant;

  @BeforeEach
  void setup() {
    tenant = tenants.findByTenantKey("default").orElseThrow().getId();
    TenantContext.set(tenant);
    org.mockito.Mockito.when(authorization.has(org.mockito.ArgumentMatchers.any(),
        org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  private ScheduledJob newJob(String type, String target) {
    ScheduledJob job = new ScheduledJob();
    job.setTenantId(tenant);
    job.setJobKey("h08-" + UUID.randomUUID());
    job.setName("h08 protocol test");
    job.setTaskType(type);
    job.setTargetRef(target);
    job.setCronExpression("0 0 9 * * *");
    job.setTimezone("UTC");
    job.setEnabled(false);
    job.setStatus(ScheduledJob.DISABLED);
    job.setCreatedBy("h08-test");
    job.setApprovalRequired(true);
    return jobs.saveAndFlush(job);
  }

  private CommandDefinition newDefinition(String key) {
    CommandDefinition definition = new CommandDefinition();
    definition.setTenantId(tenant);
    definition.setCommandKey(key);
    definition.setName("h08");
    definition.setExecutorKind("OPERATION");
    definition.setInputSchemaJson("{}");
    definition.setTargetSpecJson("{\"kind\":\"ALL\"}");
    definition.setStatus("PUBLISHED");
    definition.setApprovalRequired(true);
    return definitions.saveAndFlush(definition);
  }

  private ScheduledJobRun newRun(ScheduledJob job, String status, long token) {
    ScheduledJobRun run = new ScheduledJobRun();
    run.setTenantId(tenant);
    run.setJobId(job.getId());
    run.setIdempotencyKey("h08-" + UUID.randomUUID());
    run.setStatus(status);
    run.setFencingToken(token);
    run.setOwnerId("worker-a");
    run.setLeaseUntil(Instant.now().plusSeconds(300));
    return runs.saveAndFlush(run);
  }

  private ScheduledJobRun reload(ScheduledJobRun run) {
    return runs.findById(run.getId()).orElseThrow();
  }

  private List<AuditLog> events(String action, long runId) {
    return auditLogs.search(tenant, null, action, "scheduled-job-run:" + runId, null, null);
  }

  @Test
  void positiveSubmitSettlesThenChildSuccessCompletes() {
    CommandDefinition definition = newDefinition("h08.cmd." + UUID.randomUUID());
    ScheduledJob job = newJob("COMMAND", definition.getCommandKey());
    ScheduledJobRun run = newRun(job, ScheduledJobRun.RUNNING, 1L);

    protocol.executeRun(job, run.getId(), 1L);

    ScheduledJobRun settled = reload(run);
    assertThat(settled.getStatus()).isEqualTo(ScheduledJobRun.SUBMITTED);
    assertThat(settled.getRelatedEntityType()).isEqualTo("COMMAND");
    assertThat(settled.getRelatedEntityId()).isNotNull();
    assertThat(settled.getFencingToken()).isEqualTo(1L);
    assertThat(settled.getOwnerId()).isEqualTo("worker-a");
    // child/key singleton: exactly one task and one idempotency record for the run key
    assertThat(tasks.findByTenantIdAndCommandKeyOrderByCreatedAtDesc(tenant, definition.getCommandKey()))
        .hasSize(1);
    assertThat(records.findByTenantIdAndIdempotencyKey(tenant, tenant + ":" + run.getIdempotencyKey()))
        .isPresent();
    OperationTask child = tasks.findById(settled.getRelatedEntityId()).orElseThrow();
    assertThat(child.getStatus()).isEqualTo("PENDING_APPROVAL");

    child.setStatus("SUCCEEDED");
    tasks.saveAndFlush(child);
    protocol.settleFromChild(tenant, run.getId(), "tester");

    ScheduledJobRun done = reload(run);
    assertThat(done.getStatus()).isEqualTo(ScheduledJobRun.SUCCEEDED);
    assertThat(done.getFinishedAt()).isNotNull();
  }

  @Test
  void positiveCancelOfRunningRunConvergesToCancelled() {
    ScheduledJob job = newJob("COMMAND", "unused");
    ScheduledJobRun run = newRun(job, ScheduledJobRun.RUNNING, 1L);

    ScheduledJobRun result = protocol.cancelRun(tenant, run.getId(), "operator stop", "tester");

    assertThat(result.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED);
    ScheduledJobRun stored = reload(run);
    assertThat(stored.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED);
    assertThat(stored.getFinishedAt()).isNotNull();
    assertThat(events("SCHED_CANCEL_REQUESTED", run.getId())).hasSize(1);
    assertThat(events("SCHED_CANCELLED", run.getId())).hasSize(1);
    // terminal state rejects further cancels with 409 semantics
    assertThatThrownBy(() -> protocol.cancelRun(tenant, run.getId(), "again", "tester"))
        .isInstanceOf(OperationConflictException.class);
  }

  @Test
  void queryRefreshCancelWithoutChildConvergesToCancelled() {
    ScheduledJob job = newJob("QUERY_REFRESH", "players");
    ScheduledJobRun run = newRun(job, ScheduledJobRun.RUNNING, 1L);

    ScheduledJobRun result = protocol.cancelRun(tenant, run.getId(), "stop", "tester");

    assertThat(result.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED);
    assertThat(reload(run).getRelatedEntityId()).isNull();
  }

  @Test
  void cancelGatesAreMutuallyExclusive() {
    ScheduledJob job = newJob("COMMAND", "unused");
    ScheduledJobRun run = newRun(job, ScheduledJobRun.RUNNING, 1L);

    // T2-i0 wins first: T6-1 must then lose, T6-i becomes the only remaining gate.
    assertThat(runs.openSubmit(run.getId(), tenant, 1L, Instant.now())).isEqualTo(1);
    assertThat(runs.cancelFromRunning(run.getId(), tenant, 1L, "late")).isZero();
    assertThat(runs.writeCancelIntent(run.getId(), tenant, "late")).isEqualTo(1);
    ScheduledJobRun stored = reload(run);
    assertThat(stored.getStatus()).isEqualTo(ScheduledJobRun.SUBMITTING);
    assertThat(stored.getCancelRequested()).isEqualTo("late");
  }

  @Test
  void cancelIntentPersistedBeforeChildLandsSettlesCancellingWithChild() {
    CommandDefinition definition = newDefinition("h08.cmd." + UUID.randomUUID());
    ScheduledJob job = newJob("COMMAND", definition.getCommandKey());
    ScheduledJobRun run = newRun(job, ScheduledJobRun.SUBMITTING, 2L);
    // The late-committed ① of the old thread: child accepted under the run key.
    OperationTask child =
        commandService.submit(
            definition.getCommandKey(), Map.of(), run.getIdempotencyKey(), true, "h08-test", true);
    // T6-i persists the intent before the child lands on the run row.
    assertThat(runs.writeCancelIntent(run.getId(), tenant, "user stop")).isEqualTo(1);
    // SETTLE-OK is provably closed while the intent exists.
    assertThat(runs.settleOk(run.getId(), tenant, 2L, "COMMAND", child.getId())).isZero();

    int written =
        protocol.settleWithChild(
            tenant, run.getId(), 2L, new ScheduledRunProtocol.ChildRef("COMMAND", child.getId()),
            "tester", true);

    assertThat(written).isEqualTo(1);
    ScheduledJobRun stored = reload(run);
    // N24/T6-1R: the run was never externally visible as SUBMITTED; the intent consumed the settle.
    assertThat(stored.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED_WITH_CHILD);
    assertThat(stored.getRelatedEntityId()).isEqualTo(child.getId());
    assertThat(stored.getCancelling()).isEqualTo("user stop");
    assertThat(stored.getCancelRequested()).isEqualTo("user stop");
    assertThat(tasks.findById(child.getId()).orElseThrow().getStatus()).isEqualTo("CANCELLED");
    assertThat(events("SCHED_CANCELLED_WITH_CHILD", run.getId())).hasSize(1);
  }

  @Test
  void settleFirstThenCancelFlowsThroughT61Prime() {
    CommandDefinition definition = newDefinition("h08.cmd." + UUID.randomUUID());
    ScheduledJob job = newJob("COMMAND", definition.getCommandKey());
    ScheduledJobRun run = newRun(job, ScheduledJobRun.SUBMITTING, 2L);
    OperationTask child =
        commandService.submit(
            definition.getCommandKey(), Map.of(), run.getIdempotencyKey(), true, "h08-test", true);

    // Linearization order 2: SETTLE-OK lands before any intent.
    int written =
        protocol.settleWithChild(
            tenant, run.getId(), 2L, new ScheduledRunProtocol.ChildRef("COMMAND", child.getId()),
            "tester", true);
    assertThat(written).isEqualTo(1);
    assertThat(reload(run).getStatus()).isEqualTo(ScheduledJobRun.SUBMITTED);

    ScheduledJobRun result = protocol.cancelRun(tenant, run.getId(), "later stop", "tester");

    assertThat(result.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED_WITH_CHILD);
    assertThat(tasks.findById(child.getId()).orElseThrow().getStatus()).isEqualTo("CANCELLED");
    List<AuditLog> requested = events("SCHED_CANCEL_REQUESTED", run.getId());
    assertThat(requested).hasSize(1);
    assertThat(requested.get(0).getDetail()).contains("gate=T6-1'");
  }

  @Test
  void recoveryAfterConflictInterleaveReusesTheSingleChildAndFencesStaleTokens() {
    CommandDefinition definition = newDefinition("h08.cmd." + UUID.randomUUID());
    ScheduledJob job = newJob("COMMAND", definition.getCommandKey());
    ScheduledJobRun run = newRun(job, ScheduledJobRun.SUBMITTING, 2L);
    run.setLeaseUntil(Instant.now().minusSeconds(5));
    runs.saveAndFlush(run);
    // N25/N18: the accepted child committed late, before the recovery probe.
    OperationTask child =
        commandService.submit(
            definition.getCommandKey(), Map.of(), run.getIdempotencyKey(), true, "h08-test", true);

    int affected = recovery.recoverRun(tenant, run.getId());

    assertThat(affected).isEqualTo(1);
    ScheduledJobRun stored = reload(run);
    assertThat(stored.getStatus()).isEqualTo(ScheduledJobRun.SUBMITTED);
    assertThat(stored.getFencingToken()).isEqualTo(3L); // reclaim incremented the token
    assertThat(stored.getOwnerId()).startsWith("recovery:");
    assertThat(stored.getRelatedEntityId()).isEqualTo(child.getId());
    assertThat(tasks.findByTenantIdAndCommandKeyOrderByCreatedAtDesc(tenant, definition.getCommandKey()))
        .hasSize(1);
    List<AuditLog> resubmits = events("SCHED_RECOVERY_RESUBMIT", run.getId());
    assertThat(resubmits).hasSize(1);
    assertThat(resubmits.get(0).getDetail()).contains("path=P1-hit");

    // N15: writes carrying the pre-reclaim token update 0 rows and are recorded as fenced drops.
    assertThat(
            protocol.settleWithChild(
                tenant, run.getId(), 2L, new ScheduledRunProtocol.ChildRef("COMMAND", child.getId()),
                "stale-worker", false))
        .isZero();
    assertThat(
            runs.completeSuccess(
                run.getId(), tenant, 2L, child.getId(), "stale", Instant.now()))
        .isZero();
    assertThat(reload(run).getStatus()).isEqualTo(ScheduledJobRun.SUBMITTED);
    assertThat(events("SCHED_FENCED_DROP", run.getId())).isNotEmpty();
  }

  @Test
  void businessRejectionWithExistingIntentConvergesToCancelledNeverFailed() {
    ScheduledJob job = newJob("COMMAND", "h08-missing-" + UUID.randomUUID());
    ScheduledJobRun run = newRun(job, ScheduledJobRun.SUBMITTING, 2L);
    run.setLeaseUntil(Instant.now().minusSeconds(5));
    runs.saveAndFlush(run);
    assertThat(runs.writeCancelIntent(run.getId(), tenant, "stop first")).isEqualTo(1);

    int affected = recovery.recoverRun(tenant, run.getId());

    assertThat(affected).isEqualTo(1);
    ScheduledJobRun stored = reload(run);
    // N26: SETTLE-CANCEL-NOCHILD consumed the rejection; FAILED was never written.
    assertThat(stored.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED);
    assertThat(stored.getRelatedEntityId()).isNull();
    assertThat(events("SCHED_RECOVERY_REJECT", run.getId())).hasSize(1);
    assertThat(events("SCHED_CANCELLED", run.getId())).hasSize(1);
  }

  @Test
  void intentArrivingBetweenProbeAndResubmitIsConsumedBySettleCancel() {
    CommandDefinition definition = newDefinition("h08.cmd." + UUID.randomUUID());
    ScheduledJob job = newJob("COMMAND", definition.getCommandKey());
    ScheduledJobRun run = newRun(job, ScheduledJobRun.SUBMITTING, 2L);

    // N27: probe misses, intent lands, then the resubmit succeeds.
    assertThat(protocol.probeChild(job, run.getIdempotencyKey())).isEmpty();
    assertThat(runs.writeCancelIntent(run.getId(), tenant, "mid-flight stop")).isEqualTo(1);
    ScheduledRunProtocol.ChildRef child = protocol.submitChild(job, run.getId());
    int written =
        protocol.settleWithChild(tenant, run.getId(), 2L, child, "recovery", true);

    assertThat(written).isEqualTo(1);
    ScheduledJobRun stored = reload(run);
    assertThat(stored.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED_WITH_CHILD);
    assertThat(stored.getRelatedEntityId()).isEqualTo(child.id());
    assertThat(tasks.findById(child.id()).orElseThrow().getStatus()).isEqualTo("CANCELLED");
    assertThat(events("SCHED_CANCELLED_WITH_CHILD", run.getId())).hasSize(1);
  }

  @Test
  void exportReplayRetainsApprovalWhenTheDefinitionStartsInheriting() {
    QueryDefinition definition = new QueryDefinition();
    definition.setTenantId(tenant);
    definition.setQueryKey("h08-export-" + UUID.randomUUID());
    definition.setName("Scheduled export");
    definition.setSourceRef("players");
    definition.setDefinitionJson("{\"fields\":[\"id\"]}");
    definition.setStatus("PUBLISHED");
    queryDefinitions.saveAndFlush(definition);
    ScheduledJob schedule = newJob("EXPORT", definition.getQueryKey());
    ScheduledJobRun first = newRun(schedule, ScheduledJobRun.SUBMITTING, 1L);

    var original = protocol.submitChild(schedule, first.getId());
    assertThat(exportJobs.findById(original.id()).orElseThrow().getApprovalState()).isEqualTo("PENDING");

    definition.setExportApprovalThreshold(0);
    queryDefinitions.saveAndFlush(definition);
    assertThat(protocol.submitChild(schedule, first.getId())).isEqualTo(original);
    assertThat(exportJobs.findById(original.id()).orElseThrow().getStatus()).isEqualTo(ExportJob.PENDING_APPROVAL);

    ScheduledJobRun second = newRun(schedule, ScheduledJobRun.SUBMITTING, 1L);
    var newChild = protocol.submitChild(schedule, second.getId());
    var queued = exportJobs.findById(newChild.id()).orElseThrow();
    assertThat(queued.getId()).isNotEqualTo(original.id());
    assertThat(queued.getStatus()).isEqualTo(ExportJob.PENDING);
    assertThat(queued.getApprovalState()).isEqualTo("NOT_REQUIRED");
    assertThat(auditLogs.findByTenantIdOrderByCreatedAtDesc(tenant))
        .filteredOn(log -> "EXPORT_REQUESTED".equals(log.getAction())
            && definition.getQueryKey().equals(log.getTarget()))
        .hasSize(2);
  }

  @Test
  void exportChildCancelWaitsForTheNaturalTerminalState() {
    ScheduledJob job = newJob("EXPORT", "players");
    ScheduledJobRun run = newRun(job, ScheduledJobRun.SUBMITTED, 2L);
    ExportJob child = new ExportJob();
    child.setTenantId(tenant);
    child.setQueryKey("players");
    child.setRequestedBy("h08-test");
    child.setStatus(ExportJob.PENDING);
    child.setRequestKey(run.getIdempotencyKey());
    child = exportJobs.saveAndFlush(child);
    run.setRelatedEntityType("EXPORT");
    run.setRelatedEntityId(child.getId());
    runs.saveAndFlush(run);

    // N28: EXPORT has no withdraw API; the run stays CANCELLING while the child is active.
    ScheduledJobRun cancelling = protocol.cancelRun(tenant, run.getId(), "stop export", "tester");
    assertThat(cancelling.getStatus()).isEqualTo(ScheduledJobRun.CANCELLING);
    assertThat(reload(run).getStatus()).isEqualTo(ScheduledJobRun.CANCELLING);

    child.setStatus(ExportJob.FAILED);
    exportJobs.saveAndFlush(child);
    ScheduledJobRun converged = protocol.convergeCancelling(tenant, run.getId(), "tester");

    assertThat(converged.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED_WITH_CHILD);
    assertThat(events("SCHED_CANCELLED_WITH_CHILD", run.getId())).hasSize(1);
  }

  @Test
  void unknownFromSubmittingPreservesTheCancelIntent() {
    ScheduledJob job = newJob("COMMAND", "unused");
    ScheduledJobRun run = newRun(job, ScheduledJobRun.SUBMITTING, 2L);
    assertThat(runs.writeCancelIntent(run.getId(), tenant, "keep me")).isEqualTo(1);

    assertThat(runs.markUnknownFromSubmitting(run.getId(), tenant, 2L, Instant.now())).isEqualTo(1);

    ScheduledJobRun stored = reload(run);
    assertThat(stored.getStatus()).isEqualTo(ScheduledJobRun.UNKNOWN);
    assertThat(stored.getErrorSummary()).contains("cancel_requested=keep me");
    assertThat(stored.getCancelRequested()).isEqualTo("keep me");
    // T9R is a safe-terminal exception: stale tokens cannot rewrite it.
    assertThat(runs.settleOk(run.getId(), tenant, 2L, "COMMAND", 1L)).isZero();
  }

  @Test
  void t3AndT4RefuseCancellingRows() {
    CommandDefinition definition = newDefinition("h08.cmd." + UUID.randomUUID());
    ScheduledJob job = newJob("COMMAND", definition.getCommandKey());
    ScheduledJobRun run = newRun(job, ScheduledJobRun.CANCELLING, 2L);
    run.setRelatedEntityType("COMMAND");
    OperationTask child =
        commandService.submit(
            definition.getCommandKey(), Map.of(), run.getIdempotencyKey(), true, "h08-test", true);
    run.setRelatedEntityId(child.getId());
    runs.saveAndFlush(run);

    // Late child callbacks must not overwrite CANCELLING.
    assertThat(
            runs.completeSuccess(run.getId(), tenant, 2L, child.getId(), "late", Instant.now()))
        .isZero();
    assertThat(runs.completeFailure(run.getId(), tenant, 2L, child.getId(), "late", Instant.now()))
        .isZero();
    assertThat(reload(run).getStatus()).isEqualTo(ScheduledJobRun.CANCELLING);

    // The only exit is T6-2, here withdrawing the COMMAND child through its idempotent cancel API.
    ScheduledJobRun converged = protocol.convergeCancelling(tenant, run.getId(), "tester");
    assertThat(converged.getStatus()).isEqualTo(ScheduledJobRun.CANCELLED_WITH_CHILD);
    assertThat(tasks.findById(child.getId()).orElseThrow().getStatus()).isEqualTo("CANCELLED");
  }

  @Test
  void protocolBClaimLedgerWindowsAndTakeover() {
    String commandKey = "h08-takeover-" + UUID.randomUUID();
    CommandDefinition definition = new CommandDefinition();
    definition.setTenantId(tenant);
    definition.setCommandKey(commandKey);
    definition.setName("takeover");
    definition.setExecutorKind("OPERATION");
    definition.setInputSchemaJson("{}");
    definition.setTargetSpecJson("{\"kind\":\"ALL\"}");
    definition.setStatus("PUBLISHED");
    definition.setApprovalRequired(true);
    definitions.saveAndFlush(definition);
    ScheduledJob job = newJob("COMMAND", commandKey);
    job.setEnabled(true);
    job.setStatus(ScheduledJob.ACTIVE);
    job.setNextRunAt(Instant.now().minusSeconds(10));
    job = jobs.saveAndFlush(job);
    // Use the persisted value: H2 truncates nanos, and claimDue matches on exact equality.
    Instant due = jobs.findById(job.getId()).orElseThrow().getNextRunAt();
    String key = "schedule:" + job.getId() + ":" + due.toEpochMilli();
    String owner = "instance-a:1";

    // C1: claim CAS + CLAIMED ledger commit together; a competing claim loses the CAS.
    var claim = protocol.claimWithLedger(job, due, Instant.now().plusSeconds(3600), owner, key);
    assertThat(claim).isPresent();
    assertThat(protocol.claimWithLedger(job, due, Instant.now().plusSeconds(7200), "instance-b:1", key))
        .isEmpty();
    ScheduledJobClaim storedClaim = claims.findById(claim.get().getId()).orElseThrow();
    assertThat(storedClaim.getState()).isEqualTo(ScheduledJobClaim.CLAIMED);
    assertThat(storedClaim.getRunId()).isNull();
    assertThat(jobs.findById(job.getId()).orElseThrow().getNextRunAt()).isAfter(due);

    // C2: run placeholder + ledger link commit together.
    ScheduledJobRun run = protocol.linkClaimedRun(job, key, "scheduler", owner, storedClaim.getId());
    assertThat(run.getStatus()).isEqualTo(ScheduledJobRun.RUNNING);
    assertThat(run.getFencingToken()).isEqualTo(1L);
    assertThat(run.getOwnerId()).isEqualTo(owner);
    assertThat(run.getLeaseUntil()).isNotNull();
    storedClaim = claims.findById(storedClaim.getId()).orElseThrow();
    assertThat(storedClaim.getState()).isEqualTo(ScheduledJobClaim.RUN_LINKED);
    assertThat(storedClaim.getRunId()).isEqualTo(run.getId());

    // N20: a late C2 of the preempted original thread loses the link CAS and rolls its
    // placeholder back — no second run row survives for that occurrence key.
    String lateKey = key + ":late";
    ScheduledJob linkedJob = job;
    long linkedClaimId = storedClaim.getId();
    assertThatThrownBy(
            () -> protocol.linkClaimedRun(linkedJob, lateKey, "scheduler", "instance-a:2", linkedClaimId))
        .isInstanceOf(ScheduledRunProtocol.LateLinkConflictException.class);
    assertThat(runs.findByTenantIdAndIdempotencyKey(tenant, lateKey)).isEmpty();

    // N19/T8a: an unlinked CLAIMED row beyond the grace window is taken over by recovery.
    ScheduledJobClaim orphan = new ScheduledJobClaim();
    orphan.setTenantId(tenant);
    orphan.setJobId(job.getId());
    orphan.setDueAt(due.minusSeconds(3600));
    orphan.setIdempotencyKey(key + ":orphan");
    orphan.setState(ScheduledJobClaim.CLAIMED);
    orphan.setClaimOwner("instance-crashed:1");
    orphan.setClaimedAt(Instant.now().minusSeconds(120));
    orphan = claims.saveAndFlush(orphan);
    recovery.recoverClaimLedger();
    ScheduledJobClaim taken = claims.findById(orphan.getId()).orElseThrow();
    assertThat(taken.getState()).isEqualTo(ScheduledJobClaim.RUN_LINKED);
    assertThat(taken.getRunId()).isNotNull();
    ScheduledJobRun takenRun = runs.findById(taken.getRunId()).orElseThrow();
    assertThat(takenRun.getStatus()).isEqualTo(ScheduledJobRun.SUBMITTED);
    assertThat(takenRun.getRelatedEntityId()).isNotNull();
    assertThat(
            auditLogs.search(tenant, null, "SCHED_CLAIM_TAKEOVER", null, null, null))
            .isNotEmpty();

    // T8b CAS: the MISSED transition is single-winner.
    ScheduledJobClaim missed = new ScheduledJobClaim();
    missed.setTenantId(tenant);
    missed.setJobId(job.getId());
    missed.setDueAt(due);
    missed.setIdempotencyKey(key + ":missed");
    missed.setState(ScheduledJobClaim.CLAIMED);
    missed.setClaimOwner("instance-crashed:2");
    missed = claims.saveAndFlush(missed);
    assertThat(claims.markMissed(missed.getId())).isEqualTo(1);
    assertThat(claims.markMissed(missed.getId())).isZero();
    assertThat(claims.findById(missed.getId()).orElseThrow().getState())
        .isEqualTo(ScheduledJobClaim.MISSED);
  }
}
