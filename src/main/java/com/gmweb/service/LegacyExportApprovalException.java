package com.gmweb.service;

/** Classified legacy approval outcome; diagnostics never include query or row values. */
public class LegacyExportApprovalException extends RuntimeException {
  public enum Reason {
    NOT_FOUND,
    SELF_APPROVAL,
    CONFLICT,
    EXPIRED,
    STATE_INCONSISTENT
  }

  private final Reason reason;

  private LegacyExportApprovalException(Reason reason, String message) {
    super(message);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }

  public static LegacyExportApprovalException notFound() {
    return new LegacyExportApprovalException(Reason.NOT_FOUND, "Legacy export approval not found");
  }

  public static LegacyExportApprovalException selfApproval() {
    return new LegacyExportApprovalException(Reason.SELF_APPROVAL, "Requester cannot approve own export");
  }

  public static LegacyExportApprovalException conflict() {
    return new LegacyExportApprovalException(Reason.CONFLICT, "Legacy export has a conflicting approval state");
  }

  public static LegacyExportApprovalException expired() {
    return new LegacyExportApprovalException(Reason.EXPIRED, "Legacy export approval has expired");
  }

  public static LegacyExportApprovalException inconsistent(String status, String approvalState) {
    return new LegacyExportApprovalException(
        Reason.STATE_INCONSISTENT,
        "Inconsistent legacy approval state pair: " + status + "/" + approvalState);
  }
}
