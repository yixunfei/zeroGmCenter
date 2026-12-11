package com.gmweb.repo;

import java.time.Instant;
import org.springframework.transaction.annotation.Transactional;

/** Commits a successful RUNNING claim before export execution starts. */
public class ExportJobClaimRepositoryImpl implements ExportJobClaimRepository {
  private final ExportJobApprovalStore approvals;

  public ExportJobClaimRepositoryImpl(ExportJobApprovalStore approvals) {
    this.approvals = approvals;
  }

  /** now is display metadata only; the validity predicate is evaluated entirely by the DB. */
  @Override
  @Transactional
  public int claim(Long tenant, Long id, Instant now) {
    return approvals.claim(tenant, id);
  }
}
