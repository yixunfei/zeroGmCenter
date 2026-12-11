package com.gmweb.service;

import com.gmweb.model.ScheduledJobRun;
import com.gmweb.repo.*;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Short REQUIRED owners; protocol loops and their original audits remain outside. */
@Service
public class LegacyApprovalParentWriteService {
  static final class PendingReceipt extends LegacyApprovalWriteReceipt {
    private PendingReceipt(long tenant, LegacyApprovalObservationStore.Parent row, long child) {
      super(tenant, row.jobId(), row.id(), child, LegacyApprovalHint.Kind.APPROVAL_PENDING,
          LegacyApprovalHint.Outcome.SUBMITTED);
    }
  }
  static final class UnknownReceipt extends LegacyApprovalWriteReceipt {
    private UnknownReceipt(long tenant, LegacyApprovalObservationStore.Parent row, Long child) {
      super(tenant, row.jobId(), row.id(), child, LegacyApprovalHint.Kind.PARENT_UNKNOWN,
          LegacyApprovalHint.Outcome.UNKNOWN);
    }
  }
  private final ScheduledJobRunRepository runs;
  private final ScheduledJobRepository jobs;
  private final LegacyApprovalObservationStore parents;
  private final LegacyApprovalCommitHooks hooks;
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalSourceDispatcher sourceDispatcher;
  public LegacyApprovalParentWriteService(ScheduledJobRunRepository runs, ScheduledJobRepository jobs,
      LegacyApprovalObservationStore parents, LegacyApprovalCommitHooks hooks) {
    this.runs = runs; this.jobs = jobs; this.parents = parents; this.hooks = hooks;
  }
  @Transactional
  public int settleOk(long run, long tenant, long token, String type, long child) {
    var row = runs.findByTenantIdAndId(tenant, run).orElse(null);
    int changed = runs.settleOk(run, tenant, token, type, child);
    if (changed == 1 && "EXPORT".equals(type)) {
      if (export(tenant, row))
        register(row, LegacyApprovalHint.Kind.APPROVAL_PENDING, LegacyApprovalHint.Outcome.SUBMITTED, child);
      if (child > 0) sourceParent(tenant, run, ScheduledJobRun.SUBMITTED)
          .filter(actual -> "EXPORT".equals(actual.type()) && java.util.Objects.equals(actual.childId(), child))
          .ifPresent(actual -> sourceDispatcher.afterCommit(new PendingReceipt(tenant, actual, child)));
    }
    return changed;
  }
  @Transactional
  public int markUnknown(long run, long tenant, long token, long child, String reason, Instant now) {
    var row = runs.findByTenantIdAndId(tenant, run).orElse(null);
    int changed = runs.markUnknown(run, tenant, token, child, reason, now);
    if (changed == 1) {
      if (export(tenant, row))
        register(row, LegacyApprovalHint.Kind.PARENT_UNKNOWN, LegacyApprovalHint.Outcome.UNKNOWN, child);
      if (child > 0) sourceParent(tenant, run, ScheduledJobRun.UNKNOWN)
          .filter(actual -> "EXPORT".equals(actual.type()) && java.util.Objects.equals(actual.childId(), child))
          .ifPresent(actual -> sourceDispatcher.afterCommit(new UnknownReceipt(tenant, actual, child)));
    }
    return changed;
  }
  @Transactional
  public int markUnknownFromSubmitting(long run, long tenant, long token, Instant now) {
    var row = runs.findByTenantIdAndId(tenant, run).orElse(null);
    int changed = runs.markUnknownFromSubmitting(run, tenant, token, now);
    if (changed == 1) {
      if (export(tenant, row)) {
        Long child = "EXPORT".equals(row.getRelatedEntityType()) ? row.getRelatedEntityId() : null;
        register(row, LegacyApprovalHint.Kind.PARENT_UNKNOWN, LegacyApprovalHint.Outcome.UNKNOWN, child);
      }
      sourceParent(tenant, run, ScheduledJobRun.UNKNOWN)
          .filter(actual -> ("EXPORT".equals(actual.type())
              && (actual.childId() == null || actual.childId() > 0))
              || (actual.type() == null && actual.childId() == null))
          .ifPresent(actual -> sourceDispatcher.afterCommit(new UnknownReceipt(tenant, actual, actual.childId())));
    }
    return changed;
  }
  private boolean export(long tenant, ScheduledJobRun row) {
    return row != null && jobs.findByTenantIdAndId(tenant, row.getJobId())
        .map(job -> "EXPORT".equals(job.getTaskType())).orElse(false);
  }
  private java.util.Optional<LegacyApprovalObservationStore.Parent> sourceParent(long tenant, long run, String status) {
    if (tenant <= 0 || run <= 0) return java.util.Optional.empty();
    // The scalar projection sees this transaction's bulk writes without clearing managed entities.
    return parents.parent(tenant, run).filter(actual -> status.equals(actual.status())
        && "EXPORT".equals(actual.taskType()) && actual.jobId() != null && actual.jobId() > 0
        && java.util.Objects.equals(actual.jobId(), actual.foundJobId()));
  }
  private void register(ScheduledJobRun row, LegacyApprovalHint.Kind kind,
      LegacyApprovalHint.Outcome outcome, Long child) {
    hooks.register(new LegacyApprovalHint(row.getTenantId(), kind, null, row.getId(),
        row.getJobId(), child, LegacyApprovalHint.Change.UPDATED_ONE, outcome));
  }
}
