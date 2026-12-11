package com.gmweb.service;

/** A fixed structural failure; no input, underlying exception or partial result is retained. */
final class PreparedApprovalValuesException extends RuntimeException {
  PreparedApprovalValuesException() { super("PREPARED_VALUES_INVALID", null, false, false); }
  @Override public String toString() { return "PreparedApprovalValuesException"; }
}
