package com.gmweb.service;

import com.gmweb.repo.LegacyExportArtifactSql;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LegacyExportFailureService {
  static final class FailedReceipt extends LegacyApprovalWriteReceipt {
    private FailedReceipt(long tenant, long child) { super(tenant, null, null, child,
        LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.FAILED); }
  }
  private final LegacyExportArtifactSql sql;
  private final LegacyApprovalCommitHooks hooks;
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalSourceDispatcher sourceDispatcher;
  public LegacyExportFailureService(LegacyExportArtifactSql sql, LegacyApprovalCommitHooks hooks) {
    this.sql = sql; this.hooks = hooks;
  }
  @Transactional
  public int markFailed(long tenantId, long childId, String reason) {
    int changed = sql.markFailed(tenantId, childId, reason);
    if (changed == 1) {
      hooks.register(LegacyApprovalHint.child(tenantId, childId,
          LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.FAILED));
      sourceDispatcher.afterCommit(new FailedReceipt(tenantId, childId));
    }
    return changed;
  }
}
