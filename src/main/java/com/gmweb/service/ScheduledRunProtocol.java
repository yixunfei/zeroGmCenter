package com.gmweb.service;

import com.gmweb.model.OperationTask;
import com.gmweb.model.ScheduledJob;
import com.gmweb.model.ScheduledJobClaim;
import com.gmweb.model.ScheduledJobRun;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.ScheduledJobClaimRepository;
import com.gmweb.repo.ScheduledJobRepository;
import com.gmweb.repo.ScheduledJobRunRepository;
import com.gmweb.web.OperationConflictException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * H08 R4 recovery/cancel adjudication protocol. Every durable transition is a single-row CAS in
 * its own short transaction; no worker write outside T2-i0/SETTLE touches cancel fields, and T6-i
 * is the only user-intent gate (SUBMITTING rows only, never a worker write permission).
 *
 * <p>Lock-order note (T6-i vs SETTLE-OK): T6-i is a lone single-row CAS that never calls child
 * APIs and never holds a second row lock; SETTLE-OK only runs after the child accept returns, also
 * as a lone single-row CAS. Both orders therefore linearize without deadlock, and the consumed
 * intent is recorded by the SCHED_RECOVERY_RESUBMIT / SCHED_CANCEL_REQUESTED audit pair.
 */
@Service
public class ScheduledRunProtocol {
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalParentWriteService parentWriter;
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalCommitHooks commitHooks;
  private final ScheduledJobRepository jobs;
  private final ScheduledJobRunRepository runs;
  private final ScheduledJobClaimRepository claims;
  private final OperationTaskRepository operationTasks;
  private final ExportJobRepository exportJobs;
  private final CommandEngineService commands;
  private final ExportJobService exports;
  private final QueryEngineService queries;
  private final ScheduledExecutionPolicy executionPolicy;
  private final AuditService audit;
  private final com.gmweb.notification.NotificationService notifications;
  private final RunOnceEventService onceEvents;
  @org.springframework.beans.factory.annotation.Autowired
  private ScheduledUnknownResolveService manualResolve;
  private final Duration lease;
  private final int childUnknownAfter;
  private volatile Runnable beforeChildPersist = () -> {};

  public ScheduledRunProtocol(
      ScheduledJobRepository jobs,
      ScheduledJobRunRepository runs,
      ScheduledJobClaimRepository claims,
      OperationTaskRepository operationTasks,
      ExportJobRepository exportJobs,
      CommandEngineService commands,
      ExportJobService exports,
      QueryEngineService queries,
      ScheduledExecutionPolicy executionPolicy,
      AuditService audit,
      com.gmweb.notification.NotificationService notifications,
      RunOnceEventService onceEvents,
      @Value("${app.scheduler.lease-seconds:300}") long leaseSeconds,
      @Value("${app.scheduler.recovery.child-unknown-after:5}") int childUnknownAfter) {
    this.jobs = jobs;
    this.runs = runs;
    this.claims = claims;
    this.operationTasks = operationTasks;
    this.exportJobs = exportJobs;
    this.commands = commands;
    this.exports = exports;
    this.queries = queries;
    this.executionPolicy = executionPolicy;
    this.audit = audit;
    this.notifications = notifications;
    this.onceEvents = onceEvents;
    this.lease = Duration.ofSeconds(leaseSeconds);
    this.childUnknownAfter = childUnknownAfter;
  }

  static boolean isBusinessRejection(RuntimeException e) {
    return e instanceof IllegalArgumentException
        || e instanceof org.springframework.security.access.AccessDeniedException
        || e instanceof OperationConflictException
        || e instanceof IllegalStateException;
  }

  static String rejectionLabel(RuntimeException e) {
    return "business rejection: " + e.getClass().getSimpleName();
  }

  public Duration lease() {
    return lease;
  }

  /** Test seam: runs after a miss and before the competing insert. Production leaves it empty. */
  public void setBeforeChildPersist(Runnable hook) {
    this.beforeChildPersist = hook == null ? () -> {} : hook;
  }

  public Optional<ScheduledJobRun> findRun(long tenantId, long runId) {
    return runs.findByTenantIdAndId(tenantId, runId);
  }

  // ---- C1/C2 (protocol B) ---------------------------------------------------------------------

  /** C1: due-claim CAS plus the CLAIMED ledger insert commit in one transaction. */
  @org.springframework.transaction.annotation.Transactional
  public Optional<ScheduledJobClaim> claimWithLedger(
      ScheduledJob job, Instant due, Instant nextRunAt, String owner, String idempotencyKey) {
    if (jobs.claimDue(job.getId(), due, nextRunAt) != 1) return Optional.empty();
    ScheduledJobClaim claim = new ScheduledJobClaim();
    claim.setTenantId(job.getTenantId());
    claim.setJobId(job.getId());
    claim.setDueAt(due);
    claim.setIdempotencyKey(idempotencyKey);
    claim.setState(ScheduledJobClaim.CLAIMED);
    claim.setClaimOwner(owner);
    return Optional.of(claims.save(claim));
  }

  /**
   * C2/T8a: run placeholder plus ledger link CAS in one transaction. A losing link CAS (late C2
   * of a preempted thread) rolls back the placeholder with this transaction.
   */
  @org.springframework.transaction.annotation.Transactional
  public ScheduledJobRun linkClaimedRun(
      ScheduledJob job, String idempotencyKey, String actor, String owner, long claimId) {
    ScheduledJobRun run = newRun(job, idempotencyKey, actor, owner);
    run = runs.save(run);
    if (claims.linkRun(claimId, run.getId()) != 1) {
      throw new LateLinkConflictException(run.getId());
    }
    return run;
  }

  /** Run placeholder without a ledger row (manual trigger path). */
  public ScheduledJobRun newRun(ScheduledJob job, String idempotencyKey, String actor, String owner) {
    ScheduledJobRun run = new ScheduledJobRun();
    run.setTenantId(job.getTenantId());
    run.setJobId(job.getId());
    run.setIdempotencyKey(idempotencyKey);
    run.setTriggeredBy(actor);
    run.setStartedAt(Instant.now());
    run.setStatus(ScheduledJobRun.RUNNING);
    run.setFencingToken(1L);
    run.setOwnerId(owner);
    run.setLeaseUntil(Instant.now().plus(lease));
    return run;
  }

  public static final class LateLinkConflictException extends RuntimeException {
    private final long runId;

    LateLinkConflictException(long runId) {
      super("ledger claim is no longer linkable");
      this.runId = runId;
    }

    public long runId() {
      return runId;
    }
  }

  // ---- T2: submit window ------------------------------------------------------------------------

  /** T2-i0 plus child accept plus SETTLE; invoked by the original worker thread. */
  public void executeRun(ScheduledJob job, long runId, long token) {
    long tenantId = job.getTenantId();
    if (runs.openSubmit(runId, tenantId, token, Instant.now()) != 1) {
      ScheduledJobRun run = runs.findByTenantIdAndId(tenantId, runId).orElse(null);
      if (run == null) return;
      // Token compare first: whatever status the row reached, a different token means this
      // thread's write was refused because the lease was reclaimed — a genuine fenced drop
      // that must be recorded even when the new owner already landed a terminal state.
      if (run.getFencingToken() != token) {
        fencedDrop(run, "openSubmit");
        return;
      }
      // Same token: T6-1/T6-i won the gate or this owner's settle already landed — idempotent exit.
      return;
    }
    try {
      executionPolicy.requireExecution(job);
      if ("QUERY_REFRESH".equals(job.getTaskType())) {
        queries.runPublished(
            job.getTargetRef(), Map.of("page", 0, "pageSize", 1000, "cache", true, "refresh", true));
        settleQueryRefresh(tenantId, runId, token, true, null, "worker");
        return;
      }
      ChildRef child = submitChild(job, runId);
      settleWithChild(tenantId, runId, token, child, "worker", true);
    } catch (RuntimeException e) {
      if (isBusinessRejection(e)) {
        if ("QUERY_REFRESH".equals(job.getTaskType())) {
          settleQueryRefresh(tenantId, runId, token, false, rejectionLabel(e), "worker");
        } else {
          settleRejected(tenantId, runId, token, rejectionLabel(e), "worker");
        }
      } else {
        // ① outcome unknown: stay SUBMITTING, renew, and defer to T5R. Never write FAILED here.
        runs.renew(runId, tenantId, currentOwner(tenantId, runId), token, Instant.now().plus(lease),
            ScheduledJobRun.TERMINAL);
        audit(tenantId, "SCHED_SUBMIT_UNCERTAIN", runId, "worker submit outcome unknown; recovery owns the run");
      }
    }
  }

  /** ②: business-call-layer validation, replayed on every resubmit (R3 §7). */
  public void requireExecution(ScheduledJob job) {
    executionPolicy.requireExecution(job);
  }

  /** ①: accept the child exactly once through the existing accept paths. */
  public ChildRef submitChild(ScheduledJob job, long runId) {
    switch (job.getTaskType()) {
      case "COMMAND" -> {
        beforeChildPersist.run();
        OperationTask task =
            commands.submit(
                job.getTargetRef(), Map.of(), idempotencyKeyOf(runId), true, job.getCreatedBy(),
                job.isApprovalRequired());
        return new ChildRef("COMMAND", task.getId());
      }
      case "EXPORT" -> {
        var export =
            exports.request(
                job.getTargetRef(), Map.of("page", 0, "pageSize", 1000), "CSV", job.getCreatedBy(),
                idempotencyKeyOf(runId));
        return new ChildRef("EXPORT", export.getId());
      }
      default -> throw new IllegalArgumentException("taskType has no child accept path");
    }
  }

  private String idempotencyKeyOf(long runId) {
    return runs.findById(runId).orElseThrow().getIdempotencyKey();
  }

  public record ChildRef(String type, long id) {}

  /** P1 probe: read-only verification by the single accepted anchor. */
  public Optional<ChildRef> probeChild(ScheduledJob job, String idempotencyKey) {
    return switch (job.getTaskType()) {
      case "COMMAND" ->
          commands.findAcceptedByIdempotencyKey(idempotencyKey).map(t -> new ChildRef("COMMAND", t.getId()));
      case "EXPORT" ->
          exports.findByRequestKey(idempotencyKey).map(e -> new ChildRef("EXPORT", e.getId()));
      default -> Optional.empty();
    };
  }

  // ---- SETTLE pairs ------------------------------------------------------------------------------

  /**
   * SETTLE-OK with the T6-1R counterexample branch: on 0 rows the row is reread exactly once, and
   * a persisted cancel intent converts the same accept into SETTLE-CANCEL with the child attached
   * atomically. SUBMITTED/FAILED are never written before reading cancel_requested.
   */
  public int settleWithChild(long tenantId, long runId, long token, ChildRef child, String actor,
      boolean runCancelConvergence) {
    if (parentWriter.settleOk(runId, tenantId, token, child.type(), child.id()) == 1) return 1;
    ScheduledJobRun run = runs.findByTenantIdAndId(tenantId, runId).orElse(null);
    if (run == null) return 0;
    if (run.getFencingToken() != token) {
      fencedDrop(run, "settleOk");
      return 0;
    }
    if (ScheduledJobRun.SUBMITTING.equals(run.getStatus()) && run.getCancelRequested() != null) {
      if (runs.settleCancel(runId, tenantId, token, child.type(), child.id()) == 1) {
        if (runCancelConvergence) convergeCancelling(tenantId, runId, actor);
        return 1;
      }
      ScheduledJobRun after = runs.findByTenantIdAndId(tenantId, runId).orElse(null);
      if (after != null && after.getFencingToken() != token) fencedDrop(after, "settleCancel");
      return 0;
    }
    // Already settled, cancelled or terminal by a peer: idempotent exit.
    return 0;
  }

  /** SETTLE-FAIL / SETTLE-CANCEL-NOCHILD pair for explicit business rejections. */
  public int settleRejected(long tenantId, long runId, long token, String error, String actor) {
    if (runs.settleFail(runId, tenantId, token, error, Instant.now()) == 1) return 1;
    ScheduledJobRun run = runs.findByTenantIdAndId(tenantId, runId).orElse(null);
    if (run == null) return 0;
    if (run.getFencingToken() != token) {
      fencedDrop(run, "settleFail");
      return 0;
    }
    if (ScheduledJobRun.SUBMITTING.equals(run.getStatus()) && run.getCancelRequested() != null) {
      if (runs.settleCancelNoChild(runId, tenantId, token) == 1) {
        convergeCancelling(tenantId, runId, actor);
        return 1;
      }
      ScheduledJobRun after = runs.findByTenantIdAndId(tenantId, runId).orElse(null);
      if (after != null && after.getFencingToken() != token) fencedDrop(after, "settleCancelNoChild");
      return 0;
    }
    return 0;
  }

  /** QUERY_REFRESH ②': direct terminal write that still yields to a persisted cancel intent. */
  public int settleQueryRefresh(long tenantId, long runId, long token, boolean success,
      String error, String actor) {
    String outcome = success ? ScheduledJobRun.SUCCEEDED : ScheduledJobRun.FAILED;
    if (runs.settleQueryRefresh(runId, tenantId, token, outcome, error, Instant.now()) == 1) return 1;
    ScheduledJobRun run = runs.findByTenantIdAndId(tenantId, runId).orElse(null);
    if (run == null) return 0;
    if (run.getFencingToken() != token) {
      fencedDrop(run, "settleQueryRefresh");
      return 0;
    }
    if (ScheduledJobRun.SUBMITTING.equals(run.getStatus()) && run.getCancelRequested() != null) {
      if (runs.settleCancelNoChild(runId, tenantId, token) == 1) {
        convergeCancelling(tenantId, runId, actor);
        return 1;
      }
    }
    return 0;
  }

  // ---- T6: cancel chain --------------------------------------------------------------------------

  /**
   * T6-1 (RUNNING+token) → T6-i (SUBMITTING intent gate) → reread → T6-1' (SUBMITTED+token) /
   * CANCELLING idempotent / terminal 409.
   */
  public ScheduledJobRun cancelRun(long tenantId, long runId, String reason, String actor) {
    ScheduledJobRun run =
        runs.findByTenantIdAndId(tenantId, runId)
            .orElseThrow(() -> new IllegalArgumentException("Scheduled job run not found"));
    if (ScheduledJobRun.TERMINAL.contains(run.getStatus())) {
      throw new OperationConflictException("run already terminal: " + run.getStatus());
    }
    long token = run.getFencingToken();
    if (runs.cancelFromRunning(runId, tenantId, token, reason) == 1) {
      audit(tenantId, "SCHED_CANCEL_REQUESTED", runId, "gate=T6-1,reason=" + abbreviate(reason));
      return convergeCancelling(tenantId, runId, actor);
    }
    if (runs.writeCancelIntent(runId, tenantId, reason) == 1) {
      audit(tenantId, "SCHED_CANCEL_REQUESTED", runId, "gate=T6-i,reason=" + abbreviate(reason));
      return runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
    }
    ScheduledJobRun fresh = runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
    if (ScheduledJobRun.SUBMITTED.equals(fresh.getStatus())) {
      if (runs.cancelFromSubmitted(runId, tenantId, fresh.getFencingToken(), reason) == 1) {
        audit(tenantId, "SCHED_CANCEL_REQUESTED", runId, "gate=T6-1',reason=" + abbreviate(reason));
        return convergeCancelling(tenantId, runId, actor);
      }
      fresh = runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
    }
    if (ScheduledJobRun.CANCELLING.equals(fresh.getStatus())) {
      return convergeCancelling(tenantId, runId, actor);
    }
    if (ScheduledJobRun.TERMINAL.contains(fresh.getStatus())) {
      throw new OperationConflictException("run already terminal: " + fresh.getStatus());
    }
    throw new OperationConflictException("run cannot be cancelled in state " + fresh.getStatus());
  }

  /**
   * T6-2: the only convergence out of CANCELLING, to CANCELLED or CANCELLED_WITH_CHILD. COMMAND
   * children are withdrawn through the existing idempotent cancel API; EXPORT children have no
   * withdraw API, so the row stays CANCELLING until the child reaches a natural terminal state.
   */
  public ScheduledJobRun convergeCancelling(long tenantId, long runId, String actor) {
    ScheduledJobRun run = runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
    if (!ScheduledJobRun.CANCELLING.equals(run.getStatus())) return run;
    long token = run.getFencingToken();
    Instant now = Instant.now();
    if (run.getRelatedEntityId() == null) {
      if (runs.settleCancelled(runId, tenantId, token, now) == 1) {
        ScheduledJobRun done = runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
        audit(tenantId, "SCHED_CANCELLED", runId,
            "status=CANCELLED,reason=" + abbreviate(done.getCancelling())
                + ",cancelRequested=" + abbreviate(done.getCancelRequested()));
        notifyCancel(tenantId, done, "CANCELLED", null);
      }
      return runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
    }
    String childType = run.getRelatedEntityType();
    long childId = run.getRelatedEntityId();
    if ("COMMAND".equals(childType)) {
      try {
        commands.cancelScheduled(childId, run.getCancelling() == null ? "cancelled" : run.getCancelling(), actor);
      } catch (RuntimeException e) {
        audit(tenantId, "SCHED_CANCEL_CHILD_PENDING", runId, "command child cancel deferred");
        return run;
      }
      if (runs.settleCancelledWithChild(runId, tenantId, token, childId, now) == 1) {
        ScheduledJobRun done = runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
        String childStatus = operationTasks.findById(childId).map(OperationTask::getStatus).orElse("UNKNOWN");
        audit(tenantId, "SCHED_CANCELLED_WITH_CHILD", runId,
            "status=CANCELLED_WITH_CHILD,childType=COMMAND,childId=" + childId
                + ",childStatus=" + childStatus + ",cancelRequested=" + abbreviate(done.getCancelRequested()));
        notifyCancel(tenantId, done, "CANCELLED_WITH_CHILD", "COMMAND:" + childId + ":" + childStatus);
      }
      return runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
    }
    if ("EXPORT".equals(childType)) {
      var child = exportJobs.findById(childId).orElse(null);
      if (child != null
          && java.util.Set.of("SUCCEEDED", "FAILED", "REJECTED", "EXPIRED").contains(child.getStatus())) {
        if (runs.settleCancelledWithChild(runId, tenantId, token, childId, now) == 1) {
          ScheduledJobRun done = runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
          audit(tenantId, "SCHED_CANCELLED_WITH_CHILD", runId,
              "status=CANCELLED_WITH_CHILD,childType=EXPORT,childId=" + childId
                  + ",childStatus=" + child.getStatus()
                  + ",cancelRequested=" + abbreviate(done.getCancelRequested()));
          notifyCancel(tenantId, done, "CANCELLED_WITH_CHILD",
              "EXPORT:" + childId + ":" + child.getStatus());
        }
        return runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
      }
      // No withdraw API (R4 §3.5.6/N28): the run stays CANCELLING until the child reaches a
      // natural terminal state. The operator gets one immediate "cannot withdraw" notice, and
      // past the wait threshold one durable escalation; both are bounded by their persisted
      // audit event instead of repeating on every lease expiry. The lease is renewed either
      // way, so the row is not re-reclaimed just to repeat the same alarm.
      if (run.getAttemptCount() + 1 >= childUnknownAfter) {
        escalateExportWait(tenantId, run, childId);
      }
      notifyExportWaitOnce(tenantId, run, childId,
          child == null ? "UNREACHABLE" : child.getStatus());
      runs.renew(runId, tenantId, run.getOwnerId(), token, now.plus(lease), ScheduledJobRun.TERMINAL);
      return runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
    }
    // Unknown child type: treat as no withdraw path, keep CANCELLING.
    return run;
  }

  // ---- T7: child outcome settle -------------------------------------------------------------------

  /** Only normal SUBMITTED recovery asks for a fresh pending observation; no new CAS is claimed. */
  public void observeSubmittedRecovery(long tenantId, long runId) {
    commitHooks.pending(tenantId, () -> {
      var run = runs.findByTenantIdAndId(tenantId, runId).orElse(null);
      if (run == null || !ScheduledJobRun.SUBMITTED.equals(run.getStatus())
          || run.getRelatedEntityId() == null || !"EXPORT".equals(run.getRelatedEntityType())) return null;
      if (!jobs.findByTenantIdAndId(tenantId, run.getJobId())
          .map(job -> "EXPORT".equals(job.getTaskType())).orElse(false)) return null;
      return new LegacyApprovalPendingObservation(tenantId, runId, run.getJobId(), run.getRelatedEntityId());
    });
  }

  /** T7/T3/T4: settle a SUBMITTED run from its child; CANCELLING/terminal rows reject callbacks. */
  public void settleFromChild(long tenantId, long runId, String actor) {
    ScheduledJobRun run = runs.findByTenantIdAndId(tenantId, runId).orElse(null);
    if (run == null || !ScheduledJobRun.SUBMITTED.equals(run.getStatus())) return;
    if (run.getRelatedEntityId() == null) return;
    long token = run.getFencingToken();
    long childId = run.getRelatedEntityId();
    Instant now = Instant.now();
    ChildOutcome outcome = childOutcome(run.getRelatedEntityType(), childId, tenantId);
    int written = 0;
    if (outcome == ChildOutcome.SUCCESS) {
      written = runs.completeSuccess(runId, tenantId, token, childId, "child succeeded", now);
    } else if (outcome == ChildOutcome.FAILURE) {
      written = runs.completeFailure(runId, tenantId, token, childId, "child terminal failure", now);
    } else if (outcome == ChildOutcome.UNDECIDABLE
        || (outcome == ChildOutcome.ACTIVE && run.getAttemptCount() + 1 >= childUnknownAfter)
        || (outcome == ChildOutcome.UNREACHABLE && run.getAttemptCount() + 1 >= childUnknownAfter)) {
      written = parentWriter.markUnknown(runId, tenantId, token, childId,
          "child outcome undecidable: " + outcome.name().toLowerCase(), now);
      if (written == 1) {
        audit(tenantId, "SCHED_RECOVERY_INCONCLUSIVE", runId,
            "T9 child=" + childId + ",class=" + outcome.name()
                + ",cancelRequested=" + abbreviate(run.getCancelRequested()));
      }
    } else {
      runs.renew(runId, tenantId, run.getOwnerId(), token, now.plus(lease), ScheduledJobRun.TERMINAL);
      audit(tenantId, "SCHED_RECOVERY_CHILD_ACTIVE", runId,
          "child=" + childId + ",class=" + outcome.name() + ",attempt=" + (run.getAttemptCount() + 1));
      return;
    }
    if (written == 0) {
      ScheduledJobRun fresh = runs.findByTenantIdAndId(tenantId, runId).orElse(null);
      if (fresh == null) return;
      if (fresh.getFencingToken() != token) {
        fencedDrop(fresh, outcome == ChildOutcome.SUCCESS ? "T3" : "T4");
      } else if (ScheduledJobRun.CANCELLING.equals(fresh.getStatus())) {
        audit(tenantId, "SCHED_LATE_CALLBACK_RECORDED", runId,
            "late child callback refused for CANCELLING row,childId=" + childId);
        convergeCancelling(tenantId, runId, actor);
      } else if (ScheduledJobRun.TERMINAL.contains(fresh.getStatus())) {
        audit(tenantId, "SCHED_LATE_CALLBACK_RECORDED", runId,
            "late child callback refused for terminal row,childId=" + childId);
      }
    }
  }

  enum ChildOutcome {
    SUCCESS,
    FAILURE,
    ACTIVE,
    UNDECIDABLE,
    UNREACHABLE
  }

  private ChildOutcome childOutcome(String childType, long childId, long tenantId) {
    try {
      if ("COMMAND".equals(childType)) {
        OperationTask task = operationTasks.findById(childId).orElse(null);
        if (task == null || !task.getTenantId().equals(tenantId)) return ChildOutcome.UNREACHABLE;
        if ("SUCCEEDED".equals(task.getStatus())) return ChildOutcome.SUCCESS;
        if ("MANUAL_REVIEW".equals(task.getStatus()) || "DEAD_LETTER".equals(task.getStatus())) {
          return ChildOutcome.UNDECIDABLE;
        }
        if (CommandEngineService.TERMINAL.contains(task.getStatus())) return ChildOutcome.FAILURE;
        return ChildOutcome.ACTIVE;
      }
      if ("EXPORT".equals(childType)) {
        var job = exportJobs.findById(childId).orElse(null);
        if (job == null || !job.getTenantId().equals(tenantId)) return ChildOutcome.UNREACHABLE;
        if ("SUCCEEDED".equals(job.getStatus())) return ChildOutcome.SUCCESS;
        if (java.util.Set.of("FAILED", "REJECTED", "EXPIRED").contains(job.getStatus())) {
          return ChildOutcome.FAILURE;
        }
        return ChildOutcome.ACTIVE;
      }
      return ChildOutcome.UNREACHABLE;
    } catch (RuntimeException probe) {
      return ChildOutcome.UNREACHABLE;
    }
  }

  /**
   * T8': operator resolves UNKNOWN only after the child anchor is read. Cancel intent stays on the
   * row. Automatic recovery never calls this, so UNKNOWN cannot be revived by a sweep.
   */
  public ScheduledJobRun resolveUnknown(long tenantId, long runId, long token, String outcome,
      String actor, String reason) {
    var identity = ScheduledUnknownResolveIdentity.current();
    if (identity.tenant() != tenantId || !identity.operator().equals(actor))
      throw new org.springframework.security.authentication.BadCredentialsException("Authentication required");
    return manualResolve.resolve(identity, runId, token, outcome, reason);
  }

  /**
   * §10.3 manual handling for an EXPORT cancel whose wait exceeded the threshold (N28). The
   * operator and reason are mandatory and the child anchor is read before anything is decided.
   * When the child meanwhile reached a natural terminal state the row converges through T6-2
   * only; while the child is still active the reconciliation is recorded and the row honestly
   * stays CANCELLING — the unresolved state is never guessed away and no withdrawal is claimed.
   */
  public ScheduledJobRun resolveExportWait(long tenantId, long runId, String actor, String reason) {
    if (actor == null || actor.isBlank() || reason == null || reason.isBlank()) {
      throw new IllegalArgumentException("operator and reason are required");
    }
    ScheduledJobRun run = runs.findByTenantIdAndId(tenantId, runId)
        .orElseThrow(() -> new IllegalArgumentException("Scheduled job run not found"));
    if (!ScheduledJobRun.CANCELLING.equals(run.getStatus())) {
      throw new OperationConflictException("manual export wait resolution requires CANCELLING");
    }
    if (!"EXPORT".equals(run.getRelatedEntityType()) || run.getRelatedEntityId() == null) {
      throw new OperationConflictException("manual export wait resolution requires an EXPORT child");
    }
    long childId = run.getRelatedEntityId();
    ChildOutcome seen = childOutcome("EXPORT", childId, tenantId);
    String anchor = "EXPORT:" + childId + ":" + seen.name();
    if (seen == ChildOutcome.SUCCESS || seen == ChildOutcome.FAILURE) {
      ScheduledJobRun converged = convergeCancelling(tenantId, runId, "manual-export-wait:" + actor);
      audit(tenantId, "SCHED_MANUAL_EXPORT_WAIT", runId,
          "actor=" + abbreviate(actor) + ",reason=" + abbreviate(reason)
              + ",anchor=" + anchor + ",outcome=" + converged.getStatus());
      return runs.findByTenantIdAndId(tenantId, runId).orElseThrow();
    }
    audit(tenantId, "SCHED_MANUAL_EXPORT_WAIT", runId,
        "actor=" + abbreviate(actor) + ",reason=" + abbreviate(reason)
            + ",anchor=" + anchor + ",outcome=STILL_CANCELLING");
    return run;
  }

  private void escalateExportWait(long tenantId, ScheduledJobRun run, long childId) {
    // D04: the unique-keyed marker is the atomic first-occurrence decision (tenant + exact run +
    // exact action); the audit fact commits with the marker, only the winner notifies.
    boolean first = onceEvents.claim(tenantId, run.getId(), "SCHED_EXPORT_WAIT_ESCALATED",
        "EXPORT CANCELLING wait exceeded; not withdrawn,childId=" + childId
            + ",cancelRequested=" + abbreviate(run.getCancelRequested()));
    if (!first) return;
    jobs.findById(run.getJobId()).ifPresent(job -> notifyEvent(
        "SCHED_EXPORT_WAIT_ESCALATED", job,
        "run " + run.getId() + " EXPORT child " + childId
            + " still open past the wait threshold; manual handling, not withdrawn"));
  }

  /** N28: the operator is told immediately that an EXPORT cancel cannot withdraw the child. */
  private void notifyExportWaitOnce(long tenantId, ScheduledJobRun run, long childId, String childStatus) {
    boolean first = onceEvents.claim(tenantId, run.getId(), "SCHED_EXPORT_WAIT_NOTICE",
        "EXPORT cancel cannot withdraw the child; run stays CANCELLING awaiting the natural terminal state"
            + ",childId=" + childId + ",childStatus=" + childStatus);
    if (!first) return;
    jobs.findById(run.getJobId()).ifPresent(job -> notifyEvent(
        "SCHED_EXPORT_WAIT_NOTICE", job,
        "run " + run.getId() + " EXPORT child " + childId
            + " cannot be withdrawn; awaiting its natural terminal state (" + childStatus + ")"));
  }

  private void notifyCancel(long tenantId, ScheduledJobRun run, String status, String childFact) {
    jobs.findById(run.getJobId()).ifPresent(job -> notifyEvent(
        status, job,
        "run=" + run.getId() + ",status=" + status
            + ",cancelRequested=" + abbreviate(run.getCancelRequested())
            + (childFact == null ? "" : ",child=" + childFact)));
  }

  // ---- shared helpers -----------------------------------------------------------------------------

  public void fencedDrop(ScheduledJobRun run, String statement) {
    audit(run.getTenantId(), "SCHED_FENCED_DROP", run.getId(),
        "statement=" + statement + ",staleTokenWrite");
  }

  public void audit(long tenantId, String event, long runId, String detail) {
    audit.record(String.valueOf(tenantId), event, "scheduled-job-run:" + runId, detail);
  }

  public void notifyEvent(String event, ScheduledJob job, String message) {
    try {
      notifications.notify(
          new com.gmweb.notification.NotificationMessage(
              event, job.getJobKey(), job.getName(), message, Map.of("jobId", job.getId())));
    } catch (RuntimeException ignored) {
      // Notification delivery must not discard durable state.
    }
  }

  private String currentOwner(long tenantId, long runId) {
    return runs.findByTenantIdAndId(tenantId, runId).map(ScheduledJobRun::getOwnerId).orElse("unknown");
  }

  private static String abbreviate(String reason) {
    if (reason == null) return "<none>";
    return reason.length() <= 100 ? reason : reason.substring(0, 100);
  }

}
