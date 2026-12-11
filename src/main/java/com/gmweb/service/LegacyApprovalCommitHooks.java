package com.gmweb.service;

import com.gmweb.security.BackgroundExecutionContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;

@Component
public class LegacyApprovalCommitHooks {
  private final LegacyApprovalHintReceiver receiver;
  private final LegacyApprovalHookDiagnostics diagnostics;
  public LegacyApprovalCommitHooks(LegacyApprovalHintReceiver receiver, LegacyApprovalHookDiagnostics diagnostics) {
    this.receiver = receiver; this.diagnostics = diagnostics;
  }
  public void register(LegacyApprovalHint hint) {
    java.util.Objects.requireNonNull(hint, "hint is required");
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || !TransactionSynchronizationManager.isSynchronizationActive())
      throw new IllegalStateException("Approval hint requires a business transaction");
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override public void afterCommit() { safeObserve(hint.tenantId(), () -> receiver.committed(hint)); }
    });
  }
  public void pending(LegacyApprovalPendingObservation request) {
    safeObserve(request.tenantId(), () -> receiver.pending(request));
  }
  /** Recovery preparation is also a best-effort side path, including reads and value validation. */
  void pending(long tenant, java.util.function.Supplier<LegacyApprovalPendingObservation> prepare) {
    safeObserve(tenant, () -> {
      var request = prepare.get();
      if (request != null) receiver.pending(request);
    });
  }
  private void safeObserve(long tenant, Runnable observe) {
    try (var context = new BackgroundExecutionContext(tenant, null, null, null)) {
      try { observe.run(); }
      catch (Exception failure) {
        try { diagnostics.observeFailed(tenant); } catch (Exception ignored) { /* best effort */ }
      }
    }
  }
}
