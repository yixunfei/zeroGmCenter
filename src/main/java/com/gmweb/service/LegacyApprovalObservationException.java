package com.gmweb.service;

/** No SQL, exception text or other sensitive storage details cross the boundary. */
public final class LegacyApprovalObservationException extends RuntimeException {
  public enum Reason { PREPARE_FAILED }
  public LegacyApprovalObservationException() { super(Reason.PREPARE_FAILED.name()); }
  public Reason reason() { return Reason.PREPARE_FAILED; }
}
