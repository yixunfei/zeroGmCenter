package com.gmweb.service;

/** A normal SUBMITTED recovery request, explicitly not a new committed CAS result. */
public record LegacyApprovalPendingObservation(long tenantId, long runId, long jobId, long childAnchor) {
  public LegacyApprovalPendingObservation {
    if (tenantId <= 0 || runId <= 0 || jobId <= 0 || childAnchor <= 0)
      throw new IllegalArgumentException("positive identity required");
  }
}
