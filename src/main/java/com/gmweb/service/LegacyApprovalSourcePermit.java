package com.gmweb.service;

import java.util.function.Consumer;
import java.util.function.Function;

/** A capability confined to one synchronous, same-thread source invocation. */
sealed abstract class LegacyApprovalSourcePermit
    permits LegacyApprovalWriteReceipt, ScheduledJobRecoveryService.RecoveryPermit {
  enum Source { COMMITTED_HINT, RECOVERY_CURRENT }
  record Value(Source source, long tenantId, Long jobId, Long runId, Long childId,
      LegacyApprovalHint.Kind kind, LegacyApprovalHint.Outcome outcome) {
    @Override public String toString() { return "LegacyApprovalSourceValue"; }
  }

  private final Value value;
  private Thread thread;
  private boolean registered;
  private boolean active;
  private boolean used;
  private boolean closed;

  LegacyApprovalSourcePermit(Value value) { this.value = value; }
  final long tenantId() { return value.tenantId(); }

  final synchronized void register() {
    if (registered || active || used || closed) throw invalid();
    registered = true;
    thread = Thread.currentThread();
  }

  final synchronized void activateCommitted() {
    if (!registered || active || used || closed || thread != Thread.currentThread()) throw invalid();
    active = true;
  }

  final synchronized void activateRecovery() {
    if (registered || active || used || closed) throw invalid();
    thread = Thread.currentThread();
    active = true;
  }

  final void consume(Consumer<Value> work) {
    consumeAndApply(value -> {
      work.accept(value);
      return null;
    });
  }

  final <T> T consumeAndApply(Function<Value, T> work) {
    synchronized (this) {
      if (!active || used || closed || thread != Thread.currentThread()
          || !LegacyApprovalSourceDispatcher.isCurrent(this)) throw invalid();
      used = true;
    }
    return work.apply(value);
  }

  final synchronized void close() { active = false; closed = true; thread = null; }
  private static IllegalStateException invalid() { return new IllegalStateException("Invalid approval source"); }
  @Override public final String toString() { return "LegacyApprovalSourcePermit"; }
}
