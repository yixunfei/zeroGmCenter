package com.gmweb.service;

import com.gmweb.model.ScheduledJob;
import com.gmweb.model.ScheduledJobClaim;
import com.gmweb.model.ScheduledJobRun;
import com.gmweb.model.ExportJob;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.ScheduledJobClaimRepository;
import com.gmweb.repo.ScheduledJobRepository;
import com.gmweb.repo.ScheduledJobRunRepository;
import com.gmweb.security.BackgroundExecutionContext;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * H08 R4 recovery sweep: claim-ledger repair (T8a/T8b) plus reclaim/fencing of expired run leases
 * and the T5/T5R/T6-2/T7 adjudication paths. Each step is a single-row CAS in its own short
 * transaction; a run is adjudicated with the post-reclaim token only.
 */
@Service
public class ScheduledJobRecoveryService {
  static final class RecoveryPermit extends LegacyApprovalSourcePermit {
    private RecoveryPermit(long tenant, long job, long run, long child) {
      super(new Value(Source.RECOVERY_CURRENT, tenant, job, run, child,
          LegacyApprovalHint.Kind.APPROVAL_PENDING, null));
    }
  }
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalParentWriteService parentWriter;
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalSourceDispatcher sourceDispatcher;
  @org.springframework.beans.factory.annotation.Autowired
  private ExportJobRepository exportJobs;
  private final ScheduledJobRepository jobs;
  private final ScheduledJobRunRepository runs;
  private final ScheduledJobClaimRepository claims;
  private final ScheduledRunProtocol protocol;
  private final QueryEngineService queries;
  private final String instanceId;
  private final Duration claimGrace;
  private final int maxUncertain;
  private final boolean enabled;

  public ScheduledJobRecoveryService(
      ScheduledJobRepository jobs,
      ScheduledJobRunRepository runs,
      ScheduledJobClaimRepository claims,
      ScheduledRunProtocol protocol,
      QueryEngineService queries,
      @Value("${app.scheduler.instance-id:local}") String instanceId,
      @Value("${app.scheduler.claim-grace-seconds:60}") long claimGraceSeconds,
      @Value("${app.scheduler.recovery.max-uncertain:5}") int maxUncertain,
      @Value("${app.scheduler.recovery.enabled:true}") boolean enabled) {
    this.jobs = jobs;
    this.runs = runs;
    this.claims = claims;
    this.protocol = protocol;
    this.queries = queries;
    this.instanceId = instanceId;
    this.claimGrace = Duration.ofSeconds(claimGraceSeconds);
    this.maxUncertain = maxUncertain;
    this.enabled = enabled;
  }

  public boolean enabled() {
    return enabled;
  }

  public int recoverDue() {
    int affected = 0;
    affected += recoverClaimLedger();
    for (ScheduledJobRun expired : runs.findExpiredLeases(ScheduledJobRun.TERMINAL, Instant.now())) {
      try {
        affected += recoverRun(expired.getTenantId(), expired.getId());
      } catch (RuntimeException isolated) {
        protocol.audit(expired.getTenantId(), "SCHED_SUBMIT_UNCERTAIN", expired.getId(),
            "recovery of one run failed closed; scan continues");
      }
    }
    return affected;
  }

  /** Reachable T8b: definition removed, disabled, or otherwise impossible to take over. */
  public int missOpenClaims(long jobId, String reason) {
    int missed = 0;
    for (ScheduledJobClaim claim : claims.findOpenClaims(jobId)) {
      if (missClaim(claim, reason)) missed++;
    }
    return missed;
  }

  private boolean missClaim(ScheduledJobClaim claim, String reason) {
    if (claims.markMissed(claim.getId()) != 1) return false;
    protocol.audit(claim.getTenantId(), "SCHED_RUN_MISSED", claim.getId(),
        "jobId=" + claim.getJobId() + ",dueAt=" + claim.getDueAt()
            + ",key=" + claim.getIdempotencyKey() + ",owner=" + claim.getClaimOwner()
            + ",reason=" + reason);
    jobs.findById(claim.getJobId()).ifPresent(job ->
        protocol.notifyEvent("SCHED_RUN_MISSED", job, "claim " + claim.getId() + " " + reason));
    return true;
  }

  // ---- T8a/T8b: claim ledger repair ---------------------------------------------------------------

  int recoverClaimLedger() {
    int affected = 0;
    for (ScheduledJobClaim claim : claims.findUnlinkedBeyondGrace(Instant.now().minus(claimGrace))) {
      Optional<ScheduledJob> job = jobs.findById(claim.getJobId());
      if (job.isEmpty()) {
        // T8b: the scheduled job vanished between C1 and C2; the claim is marked MISSED once.
        if (claims.markMissed(claim.getId()) == 1) {
          protocol.audit(claim.getTenantId(), "SCHED_RUN_MISSED", claim.getId(),
              "job removed between C1 and C2");
        }
        continue;
      }
      ScheduledJob j = job.get();
      if (!j.isEnabled() || !ScheduledJob.ACTIVE.equals(j.getStatus())) {
        missClaim(claim, "definition offline or disabled");
        continue;
      }
      try (var context = new BackgroundExecutionContext(
          j.getTenantId(), j.getGameId(), j.getEnvironmentId(), j.getCreatedBy())) {
        try {
          // T8a: the recovery thread becomes the worker, links its own run, then enters T2.
          ScheduledJobRun linked = protocol.linkClaimedRun(
              j, claim.getIdempotencyKey(), "scheduler-recovery",
              "recovery:" + instanceId + ":" + Thread.currentThread().getId(), claim.getId());
          protocol.audit(j.getTenantId(), "SCHED_CLAIM_TAKEOVER", claim.getId(),
              "recovery thread linked run " + linked.getId() + " and entered T2");
          protocol.executeRun(j, linked.getId(), linked.getFencingToken());
          affected++;
        } catch (ScheduledRunProtocol.LateLinkConflictException conflict) {
          // The original thread's late C2 won meanwhile; its rollback/audit already happened there.
          continue;
        } catch (DataIntegrityViolationException conflict) {
          // uq_scheduled_run_idem: a run for this occurrence already exists; repair the link.
          Optional<ScheduledJobRun> existing =
              runs.findByTenantIdAndIdempotencyKey(j.getTenantId(), claim.getIdempotencyKey());
          if (existing.isPresent() && claims.repairLink(claim.getId(), existing.get().getId()) == 1) {
            protocol.audit(j.getTenantId(), "SCHED_CLAIM_TAKEOVER", claim.getId(),
                "linked to pre-existing run after unique conflict");
          }
          continue;
        }
      }
    }
    return affected;
  }

  // ---- reclaim + T5/T5R/T6-2/T7 --------------------------------------------------------------------

  /** Reclaims the expired lease (token increments) and adjudicates with the fresh token. */
  public int recoverRun(long tenantId, long runId) {
    Instant now = Instant.now();
    String owner = "recovery:" + instanceId + ":" + Thread.currentThread().getId();
    if (runs.reclaim(runId, tenantId, owner, now.plus(protocol.lease()), now,
        ScheduledJobRun.TERMINAL) != 1) {
      return 0; // another owner or a terminal state won; idempotent exit
    }
    ScheduledJobRun run = runs.findByTenantIdAndId(tenantId, runId).orElse(null);
    if (run == null) return 0;
    Optional<ScheduledJob> job = jobs.findById(run.getJobId());
    if (job.isEmpty()) return 0;
    ScheduledJob j = job.get();
    try (var context = new BackgroundExecutionContext(
        tenantId, j.getGameId(), j.getEnvironmentId(), j.getCreatedBy())) {
      switch (run.getStatus()) {
        case ScheduledJobRun.RUNNING -> {
          return recoverRunning(j, run);
        }
        case ScheduledJobRun.SUBMITTING -> {
          return recoverSubmitting(j, run);
        }
        case ScheduledJobRun.SUBMITTED -> {
          protocol.observeSubmittedRecovery(tenantId, runId);
          observeRecoverySource(tenantId, runId, run.getJobId(), run.getFencingToken());
          protocol.settleFromChild(tenantId, runId, "scheduler-recovery");
          return 1;
        }
        case ScheduledJobRun.CANCELLING -> {
          protocol.convergeCancelling(tenantId, runId, "scheduler-recovery");
          return 1;
        }
        default -> {
          return 0;
        }
      }
    }
  }

  /** Preparation is only an observation opportunity; a future observer must re-read the tuple. */
  private void observeRecoverySource(long tenant, long runId, long jobId, long token) {
    try (var ignored = new BackgroundExecutionContext(tenant, null, null, null)) {
      if (tenant <= 0 || runId <= 0 || jobId <= 0 || token <= 0) return;
      var current = runs.findByTenantIdAndId(tenant, runId).orElse(null);
      if (current == null || current.getFencingToken() != token || current.getJobId() != jobId
          || !ScheduledJobRun.SUBMITTED.equals(current.getStatus()) || current.getCancelRequested() != null
          || !"EXPORT".equals(current.getRelatedEntityType()) || current.getRelatedEntityId() == null
          || current.getRelatedEntityId() <= 0) return;
      if (!jobs.findByTenantIdAndId(tenant, jobId)
          .map(job -> "EXPORT".equals(job.getTaskType())).orElse(false)) return;
      var child = exportJobs.findByTenantIdAndId(tenant, current.getRelatedEntityId()).orElse(null);
      if (child == null || !ExportJob.PENDING_APPROVAL.equals(child.getStatus())
          || !"PENDING".equals(child.getApprovalState())) return;
      sourceDispatcher.recovery(new RecoveryPermit(tenant, jobId, runId, current.getRelatedEntityId()));
    } catch (Exception ignored) {
      LegacyApprovalSourceDispatcher.failed();
    }
  }

  /** T5: expired RUNNING rows only fail when the predicate proves no side effect could exist. */
  private int recoverRunning(ScheduledJob job, ScheduledJobRun run) {
    if ("QUERY_REFRESH".equals(job.getTaskType())) {
      // Read-only work may be re-executed by the new owner (R4 §5 re-exec row).
      long token = run.getFencingToken();
      if (runs.openSubmit(run.getId(), run.getTenantId(), token, Instant.now()) != 1) {
        return 0; // T6-1/fencing won the gate meanwhile; idempotent exit
      }
      try {
        protocol.requireExecution(job);
        queries.runPublished(
            job.getTargetRef(), Map.of("page", 0, "pageSize", 1000, "cache", true, "refresh", true));
        protocol.settleQueryRefresh(
            run.getTenantId(), run.getId(), token, true, null, "scheduler-recovery");
      } catch (RuntimeException e) {
        if (ScheduledRunProtocol.isBusinessRejection(e)) {
          protocol.settleQueryRefresh(run.getTenantId(), run.getId(), token, false,
              ScheduledRunProtocol.rejectionLabel(e), "scheduler-recovery");
        } else {
          renewUncertain(run, token);
        }
      }
      return 1;
    }
    int written =
        runs.failBeforeSubmit(run.getId(), run.getTenantId(), run.getFencingToken(),
            "worker lost before submit window", Instant.now());
    if (written == 1) {
      protocol.audit(run.getTenantId(), "SCHED_RECOVERY_NO_CHILD", run.getId(),
          "expired RUNNING run had no submit window and no child");
      if (job.isNotifyOnFailure()) {
        protocol.notifyEvent("SCHEDULED_JOB_FAILED", job, "worker lost before submit window");
      }
    }
    return written;
  }

  /** T5R five paths, all sharing the same SETTLE statements as the normal worker path. */
  private int recoverSubmitting(ScheduledJob job, ScheduledJobRun run) {
    long tenantId = run.getTenantId();
    long runId = run.getId();
    long token = run.getFencingToken();
    if ("QUERY_REFRESH".equals(job.getTaskType())) {
      return recoverRunning(job, run); // submit gate already accepts SUBMITTING
    }
    Optional<ScheduledRunProtocol.ChildRef> probed;
    try {
      probed = protocol.probeChild(job, run.getIdempotencyKey());
    } catch (RuntimeException probeFailure) {
      if (ScheduledRunProtocol.isBusinessRejection(probeFailure)) {
        return reject(tenantId, runId, token, probeFailure);
      }
      renewUncertain(run, token);
      return 0;
    }
    if (probed.isPresent()) {
      protocol.settleWithChild(tenantId, runId, token, probed.get(), "scheduler-recovery", true);
      protocol.audit(tenantId, "SCHED_RECOVERY_RESUBMIT", runId, "path=P1-hit,childId=" + probed.get().id());
      return 1;
    }
    try {
      protocol.requireExecution(job);
      ScheduledRunProtocol.ChildRef child = protocol.submitChild(job, runId);
      protocol.settleWithChild(tenantId, runId, token, child, "scheduler-recovery", true);
      protocol.audit(tenantId, "SCHED_RECOVERY_RESUBMIT", runId, "path=P3-resubmit,childId=" + child.id());
      return 1;
    } catch (DataIntegrityViolationException unique) {
      try {
        Optional<ScheduledRunProtocol.ChildRef> afterConflict =
            protocol.probeChild(job, run.getIdempotencyKey());
        if (afterConflict.isPresent()) {
          protocol.settleWithChild(tenantId, runId, token, afterConflict.get(), "scheduler-recovery", true);
          protocol.audit(tenantId, "SCHED_RECOVERY_RESUBMIT", runId,
              "path=P2-conflict-reuse,childId=" + afterConflict.get().id());
          return 1;
        }
      } catch (RuntimeException reprobe) {
        if (ScheduledRunProtocol.isBusinessRejection(reprobe)) return reject(tenantId, runId, token, reprobe);
      }
      renewUncertain(run, token);
      return 0;
    } catch (RuntimeException e) {
      if (ScheduledRunProtocol.isBusinessRejection(e)) return reject(tenantId, runId, token, e);
      renewUncertain(run, token);
      return 0;
    }
  }

  private int reject(long tenantId, long runId, long token, RuntimeException e) {
    String label = ScheduledRunProtocol.rejectionLabel(e);
    int written = protocol.settleRejected(tenantId, runId, token, label, "scheduler-recovery");
    if (written == 1) {
      // R4 §9.5/N26: the audit carries the safe rejection classification (exception type only,
      // never the raw message) so an operator can tell a validation refusal from a conflict.
      protocol.audit(tenantId, "SCHED_RECOVERY_REJECT", runId,
          "explicit business rejection during resubmit,class=" + e.getClass().getSimpleName()
              + ",label=" + label);
    }
    return written;
  }

  /** P5 renew, escalating to the cancel-aware T9R safe terminal at the configured threshold. */
  private void renewUncertain(ScheduledJobRun run, long token) {
    long tenantId = run.getTenantId();
    runs.renew(run.getId(), tenantId, run.getOwnerId(), token,
        Instant.now().plus(protocol.lease()), ScheduledJobRun.TERMINAL);
    protocol.audit(tenantId, "SCHED_SUBMIT_UNCERTAIN", run.getId(),
        "temporary failure; SUBMITTING kept with lease renewed");
    if (run.getAttemptCount() + 1 >= maxUncertain) {
      if (parentWriter.markUnknownFromSubmitting(run.getId(), tenantId, token, Instant.now()) == 1) {
        ScheduledJobRun fresh = runs.findByTenantIdAndId(tenantId, run.getId()).orElse(run);
        protocol.audit(tenantId, "SCHED_RECOVERY_INCONCLUSIVE", run.getId(),
            "uncertain submit threshold reached; cancel_requested="
                + (fresh.getCancelRequested() == null ? "<none>" : fresh.getCancelRequested())
                + "; manual reconciliation by child anchor");
        jobs.findById(run.getJobId())
            .ifPresent(job -> protocol.notifyEvent("SCHED_RECOVERY_INCONCLUSIVE", job,
                "run " + run.getId() + " requires manual reconciliation by child anchor"));
      }
    }
  }
}
