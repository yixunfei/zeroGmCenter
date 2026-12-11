package com.gmweb.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Objects;

/** Immutable bounded whitelist. This value does not certify business facts or authorization. */
public record LegacyApprovalEvent(long tenantId, long jobId, long runId, Long exportId,
    Kind eventKind, Outcome committedOutcome, Parent parentStatus, Child childStatus,
    Approval approvalState, boolean manualRequired, Instant observedAt, Entry entry,
    DispatchPlan dispatchPlan) {
  public enum Kind { APPROVAL_PENDING, APPROVAL_DECIDED, APPROVAL_EXPIRED, PARENT_UNKNOWN,
    LATE_CHILD_TERMINAL, MANUAL_RESOLVED }
  public enum Outcome { PENDING, APPROVED, REJECTED, EXPIRED, UNKNOWN, SUCCEEDED, FAILED }
  public enum Parent { QUEUED, RUNNING, SUBMITTING, SUBMITTED, UNKNOWN, SUCCEEDED, FAILED, CANCELLING, CANCELLED, CANCELLED_WITH_CHILD }
  public enum Child { PENDING_APPROVAL, PENDING, RUNNING, SUCCEEDED, FAILED, REJECTED, EXPIRED, UNAVAILABLE }
  public enum Approval { PENDING, APPROVED, REJECTED, EXPIRED, NOT_REQUIRED, UNAVAILABLE }
  public enum Entry { ITEM, RUN_APPROVAL, HISTORY }
  public enum DispatchPlan { READY, DISABLED, NO_ROUTE, NO_RECIPIENT, ROUTE_INVALID }
  public LegacyApprovalEvent {
    if (tenantId <= 0 || jobId <= 0 || runId <= 0 || (exportId != null && exportId <= 0))
      throw new IllegalArgumentException("invalid event id");
    Objects.requireNonNull(eventKind); Objects.requireNonNull(committedOutcome);
    Objects.requireNonNull(parentStatus); Objects.requireNonNull(childStatus);
    Objects.requireNonNull(approvalState); Objects.requireNonNull(observedAt);
    Objects.requireNonNull(entry); Objects.requireNonNull(dispatchPlan);
    if (exportId == null && (eventKind != Kind.PARENT_UNKNOWN || childStatus != Child.UNAVAILABLE
        || approvalState != Approval.UNAVAILABLE || entry != Entry.HISTORY))
      throw new IllegalArgumentException("missing child anchor");
  }
  public String readEntry() {
    return switch (entry) {
      case ITEM -> "/api/legacy-export-approvals/items/" + exportId;
      case RUN_APPROVAL -> "/api/scheduled-jobs/" + jobId + "/runs/" + runId + "/export-approval";
      case HISTORY -> "/api/scheduled-jobs/" + jobId + "/runs";
    };
  }
  public String auditJson() {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("schemaVersion", 1); fields.put("eventKind", eventKind);
    fields.put("tenantId", tenantId); fields.put("jobId", jobId); fields.put("runId", runId);
    fields.put("exportId", exportId); fields.put("committedOutcome", committedOutcome);
    fields.put("parentStatus", parentStatus); fields.put("childStatus", childStatus);
    fields.put("approvalState", approvalState); fields.put("manualRequired", manualRequired);
    fields.put("observedAt", observedAt.toString()); fields.put("readEntry", readEntry());
    fields.put("dispatchPlan", dispatchPlan);
    try {
      String json = new ObjectMapper().writeValueAsString(fields);
      if (json.length() > 2000) throw new IllegalArgumentException("event payload too large");
      return json;
    } catch (JsonProcessingException e) { throw new IllegalArgumentException("event serialization failed"); }
  }
}
