package com.gmweb.service;

/** Only explicit read-validation outcomes; infrastructure and programming failures propagate. */
public final class LegacyExportApprovalReadException extends RuntimeException {
  public enum Kind { INVALID_REQUEST, NOT_FOUND, CONFLICT }

  public enum ReadReason {
    INVALID_PATH_ID(Kind.INVALID_REQUEST), INVALID_AFTER_ID(Kind.INVALID_REQUEST),
    INVALID_LIMIT(Kind.INVALID_REQUEST), INVALID_RUN_ID(Kind.INVALID_REQUEST),
    INVALID_REQUESTED_BY(Kind.INVALID_REQUEST), UNKNOWN_PARAMETER(Kind.INVALID_REQUEST),
    DUPLICATE_PARAMETER(Kind.INVALID_REQUEST), BODY_NOT_ALLOWED(Kind.INVALID_REQUEST),
    UNSUPPORTED_SCOPE_HEADER(Kind.INVALID_REQUEST), NOT_FOUND(Kind.NOT_FOUND),
    SCHEDULE_LINK_AMBIGUOUS(Kind.CONFLICT), SCHEDULE_LINK_CHANGED(Kind.CONFLICT),
    SCHEDULE_LINK_JOB_MISSING(Kind.CONFLICT), SCHEDULE_JOB_NOT_EXPORT(Kind.CONFLICT),
    SCHEDULE_RUN_NOT_EXPORT(Kind.CONFLICT), SCHEDULE_RUN_CHILD_MISSING(Kind.CONFLICT),
    CHILD_NOT_IN_TENANT(Kind.CONFLICT), CHILD_METADATA_INVALID(Kind.CONFLICT),
    CHILD_STATE_UNRECOGNIZED(Kind.CONFLICT), CHILD_STATE_INCONSISTENT(Kind.CONFLICT),
    RUN_STATE_UNRECOGNIZED(Kind.CONFLICT);

    private final Kind kind;
    ReadReason(Kind kind) { this.kind = kind; }
  }

  private final ReadReason reason;

  private LegacyExportApprovalReadException(ReadReason reason) {
    this.reason = java.util.Objects.requireNonNull(reason);
  }

  public static LegacyExportApprovalReadException of(ReadReason reason) {
    return new LegacyExportApprovalReadException(reason);
  }

  public Kind kind() { return reason.kind; }
  public ReadReason reason() { return reason; }
}
