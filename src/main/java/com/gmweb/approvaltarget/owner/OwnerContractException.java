package com.gmweb.approvaltarget.owner;

/** Fixed, non-chained validation failure; never retains input or an underlying exception. */
public final class OwnerContractException extends RuntimeException {
  OwnerContractException() { super("INVALID_INPUT", null, false, false); }
  @Override public String toString() { return "OwnerContractException"; }
}
