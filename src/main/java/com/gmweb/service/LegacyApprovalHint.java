package com.gmweb.service;

import java.util.Objects;

/** Historical committed changes only; never a current observation or permission to send. */
public record LegacyApprovalHint(long tenantId, Kind kind, Long childId, Long runId,
    Long jobId, Long childAnchor, Change change, Outcome committedOutcome) {
  public enum Kind { APPROVAL_PENDING, APPROVAL_DECIDED, APPROVAL_EXPIRED,
    LATE_CHILD_TERMINAL, PARENT_UNKNOWN, MANUAL_RESOLVED }
  public enum Change { UPDATED_ONE }
  public enum Outcome { SUBMITTED, APPROVED, REJECTED, EXPIRED, SUCCEEDED, FAILED, UNKNOWN }
  public LegacyApprovalHint {
    Objects.requireNonNull(kind); Objects.requireNonNull(change); Objects.requireNonNull(committedOutcome);
    if (tenantId <= 0) throw new IllegalArgumentException("positive tenant required");
    for (Long id : new Long[]{childId, runId, jobId, childAnchor})
      if (id != null && id <= 0) throw new IllegalArgumentException("positive identity required");
    boolean child = kind == Kind.APPROVAL_DECIDED || kind == Kind.APPROVAL_EXPIRED
        || kind == Kind.LATE_CHILD_TERMINAL;
    if (child ? childId == null || runId != null || jobId != null || childAnchor != null
        : childId != null || runId == null || jobId == null)
      throw new IllegalArgumentException("invalid hint identity");
    boolean valid = switch (kind) {
      case APPROVAL_PENDING -> committedOutcome == Outcome.SUBMITTED && childAnchor != null;
      case APPROVAL_DECIDED -> committedOutcome == Outcome.APPROVED || committedOutcome == Outcome.REJECTED;
      case APPROVAL_EXPIRED -> committedOutcome == Outcome.EXPIRED;
      case LATE_CHILD_TERMINAL -> java.util.Set.of(Outcome.REJECTED, Outcome.EXPIRED,
          Outcome.SUCCEEDED, Outcome.FAILED).contains(committedOutcome);
      case PARENT_UNKNOWN -> committedOutcome == Outcome.UNKNOWN;
      case MANUAL_RESOLVED -> childAnchor != null && (committedOutcome == Outcome.SUCCEEDED || committedOutcome == Outcome.FAILED);
    };
    if (!valid) throw new IllegalArgumentException("invalid committed outcome");
  }
  public static LegacyApprovalHint child(long tenant, long child, Kind kind, Outcome outcome) {
    return new LegacyApprovalHint(tenant, kind, child, null, null, null, Change.UPDATED_ONE, outcome);
  }
}
