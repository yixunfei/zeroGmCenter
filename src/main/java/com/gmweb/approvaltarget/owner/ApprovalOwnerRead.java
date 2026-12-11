package com.gmweb.approvaltarget.owner;

/**
 * Future locally captured root and its opaque, same-root freshness witness. An implementation
 * is not evidence merely because it implements this interface. A future controlled owner must
 * authenticate and check its source, scope, lease, time and fence both at read and finishRead.
 * The local SnapshotStore kernel implements this lifecycle with unavailable production SPIs; a data shape or witness alone never grants trust.
 */
public interface ApprovalOwnerRead extends AutoCloseable {
  FreshnessWitness witness();
  @Override void close();

  /** Opaque to callers; no caller-provided time, flag or signature establishes freshness. */
  interface FreshnessWitness {}
}

