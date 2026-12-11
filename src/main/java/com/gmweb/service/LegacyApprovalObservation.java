package com.gmweb.service;

import java.time.Instant;
import java.util.Objects;

/** Business facts only, with no dispatch plan or authorization claim. */
public record LegacyApprovalObservation(long tenantId, long jobId, long runId, Long exportId,
    LegacyApprovalEvent.Kind eventKind, LegacyApprovalHint.Outcome committedOutcome, Source source,
    LegacyApprovalEvent.Parent parentStatus, LegacyApprovalEvent.Child childStatus,
    LegacyApprovalEvent.Approval approvalState, Instant observedAt, boolean manualRequired,
    LegacyApprovalEvent.Entry entry) {
  public enum Source { COMMITTED_HINT, RECOVERY_CURRENT }

  public LegacyApprovalObservation {
    if (tenantId <= 0 || jobId <= 0 || runId <= 0 || (exportId != null && exportId <= 0))
      throw new IllegalArgumentException("invalid identity");
    Objects.requireNonNull(eventKind); Objects.requireNonNull(source); Objects.requireNonNull(parentStatus);
    Objects.requireNonNull(childStatus); Objects.requireNonNull(approvalState);
    Objects.requireNonNull(observedAt); Objects.requireNonNull(entry);
    if ((source == Source.COMMITTED_HINT) != (committedOutcome != null))
      throw new IllegalArgumentException("invalid historical outcome");
    if (exportId == null && (eventKind != LegacyApprovalEvent.Kind.PARENT_UNKNOWN
        || childStatus != LegacyApprovalEvent.Child.UNAVAILABLE || approvalState != LegacyApprovalEvent.Approval.UNAVAILABLE
        || entry != LegacyApprovalEvent.Entry.HISTORY)) throw new IllegalArgumentException("invalid missing child");
  }

  public String readEntry() {
    return readEntry(entry);
  }

  /** A later authorized recipient chooses an appropriate entry; this is not an authorization check. */
  public String readEntry(LegacyApprovalEvent.Entry selected) {
    Objects.requireNonNull(selected);
    if ((exportId == null) != (selected == LegacyApprovalEvent.Entry.HISTORY))
      throw new IllegalArgumentException("entry does not match child anchor");
    return switch (selected) {
      case ITEM -> "/api/legacy-export-approvals/items/" + exportId;
      case RUN_APPROVAL -> "/api/scheduled-jobs/" + jobId + "/runs/" + runId + "/export-approval";
      case HISTORY -> "/api/scheduled-jobs/" + jobId + "/runs";
    };
  }
}
