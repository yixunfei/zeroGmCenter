package com.gmweb.approvaltarget.owner;

/** Fixed code only: no original message, cause, suppressed failures or stack. */
public final class OwnerSnapshotException extends RuntimeException {
  OwnerSnapshotException() { super("OWNER_UNAVAILABLE", null, false, false); }
  @Override public String toString() { return "OwnerSnapshotException"; }
}
