package com.gmweb.service;

/** Closed vocabulary for the manual resolution boundary. */
public final class ScheduledUnknownResolveException extends RuntimeException {
  public enum Reason {
    INVALID_RUN_ID, TOKEN_REQUIRED, TOKEN_TYPE, TOKEN_RANGE, OUTCOME_REQUIRED, OUTCOME_INVALID,
    REASON_REQUIRED, REASON_INVALID, REASON_TOO_LONG, UNKNOWN_FIELD, DUPLICATE_FIELD,
    UNKNOWN_PARAMETER, UNSUPPORTED_SCOPE_HEADER, UNSUPPORTED_MEDIA_TYPE, INVALID_JSON_BODY,
    BODY_TOO_LARGE, NOT_FOUND, PARENT_NOT_UNKNOWN, STALE_TOKEN, ANCHOR_CHANGED, JOB_MISSING,
    ANCHOR_INVALID, CHILD_ANCHOR_INVALID, CHILD_NOT_IN_TENANT, CHILD_STATE_UNRECOGNIZED,
    CHILD_STATE_INCONSISTENT, CHILD_METADATA_INVALID, OUTCOME_NOT_ALLOWED, CHILD_ACTIVE,
    OUTCOME_MISMATCH, CAS_CONFLICT
  }
  private final int status;
  private final Reason reason;
  public ScheduledUnknownResolveException(int status, Reason reason) {
    super("Manual resolution rejected"); this.status = status; this.reason = reason;
  }
  public int status() { return status; }
  public Reason reason() { return reason; }
  public static ScheduledUnknownResolveException invalid(Reason reason) { return new ScheduledUnknownResolveException(400, reason); }
  public static ScheduledUnknownResolveException conflict(Reason reason) { return new ScheduledUnknownResolveException(409, reason); }
}
