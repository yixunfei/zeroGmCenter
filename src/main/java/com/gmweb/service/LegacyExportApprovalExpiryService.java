package com.gmweb.service;

import com.gmweb.model.ExportJob;
import com.gmweb.repo.ExportJobApprovalStore;
import com.gmweb.security.BackgroundExecutionContext;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The sole owner of legacy approval-expiry state and its atomic audit. */
@Service
public class LegacyExportApprovalExpiryService {
  static final class ExpiredReceipt extends LegacyApprovalWriteReceipt {
    private ExpiredReceipt(long tenant, long child) { super(tenant, null, null, child,
        LegacyApprovalHint.Kind.APPROVAL_EXPIRED, LegacyApprovalHint.Outcome.EXPIRED); }
  }
  static final class ExpiredTerminalReceipt extends LegacyApprovalWriteReceipt {
    private ExpiredTerminalReceipt(long tenant, long child) { super(tenant, null, null, child,
        LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.EXPIRED); }
  }
  public static final String OPERATOR = "system:approval-expiry";
  public static final String ACTION = "EXPORT_APPROVAL_EXPIRED";

  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalCommitHooks commitHooks;
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalSourceDispatcher sourceDispatcher;
  private final ExportJobApprovalStore approvals;
  private final AuditService audit;

  public LegacyExportApprovalExpiryService(ExportJobApprovalStore approvals, AuditService audit) {
    this.approvals = approvals;
    this.audit = audit;
  }

  /**
   * Called only after a real claim returns zero. Lock, conditional write and audit share this
   * transaction; a missing row or a losing race has no audit side effect.
   */
  @Transactional
  public boolean expireIfDue(long tenantId, long jobId) {
    var candidate = approvals.lockExpiryCandidate(tenantId, jobId).orElse(null);
    if (candidate == null || !candidate.due()) return false;
    if (!"APPROVED".equals(candidate.approvalState())) return false;
    if (!Set.of(ExportJob.PENDING, ExportJob.FAILED).contains(candidate.status())) return false;
    if (approvals.expireExpired(tenantId, jobId) != 1) return false;

    String detail = detail(jobId, candidate);
    // AuditService reads tenant context; the explicit parameter owns the database write boundary.
    try (var context = new BackgroundExecutionContext(tenantId, null, null, OPERATOR)) {
      audit.record(OPERATOR, ACTION, candidate.queryKey(), detail);
    }
    commitHooks.register(LegacyApprovalHint.child(tenantId, jobId,
        LegacyApprovalHint.Kind.APPROVAL_EXPIRED, LegacyApprovalHint.Outcome.EXPIRED));
    sourceDispatcher.afterCommit(new ExpiredReceipt(tenantId, jobId));
    commitHooks.register(LegacyApprovalHint.child(tenantId, jobId,
        LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.EXPIRED));
    sourceDispatcher.afterCommit(new ExpiredTerminalReceipt(tenantId, jobId));
    return true;
  }

  private static String detail(long jobId, ExportJobApprovalStore.ExpiryCandidate row) {
    String detail = "exportJobId=" + jobId
        + ",fromStatus=" + row.status()
        + ",validUntil=" + row.validUntil()
        + ",decidedAt=" + row.decidedAt();
    return detail.length() <= 2000 ? detail : detail.substring(0, 2000);
  }
}
