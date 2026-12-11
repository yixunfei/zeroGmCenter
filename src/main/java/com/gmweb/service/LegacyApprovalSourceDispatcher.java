package com.gmweb.service;

import com.gmweb.security.BackgroundExecutionContext;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Internal dispatch only; neither public hints nor arbitrary suppliers can create a permit. */
@Component
class LegacyApprovalSourceDispatcher {
  private static final ThreadLocal<LegacyApprovalSourcePermit> CURRENT = new ThreadLocal<>();
  private final LegacyApprovalSourceBoundary boundary;
  LegacyApprovalSourceDispatcher(LegacyApprovalSourceBoundary boundary) { this.boundary = boundary; }

  void afterCommit(LegacyApprovalWriteReceipt receipt) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || !TransactionSynchronizationManager.isSynchronizationActive())
      throw new IllegalStateException("Approval source requires a business transaction");
    receipt.register();
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override public void afterCommit() {
        try {
          receipt.activateCommitted();
          deliver(receipt);
        } catch (Exception ignored) { failed(); }
        finally { receipt.close(); }
      }
      @Override public void afterCompletion(int status) { receipt.close(); }
    });
  }

  void recovery(ScheduledJobRecoveryService.RecoveryPermit permit) {
    try {
      permit.activateRecovery();
      deliver(permit);
    } catch (Exception ignored) { failed(); }
    finally { permit.close(); }
  }

  private void deliver(LegacyApprovalSourcePermit permit) {
    var previous = CURRENT.get();
    CURRENT.set(permit);
    try {
      try (var ignored = new BackgroundExecutionContext(permit.tenantId(), null, null, null)) {
        boundary.accept(permit);
      }
    } finally {
      if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
    }
  }

  static boolean isCurrent(LegacyApprovalSourcePermit permit) { return CURRENT.get() == permit; }

  static void failed() {
    try { LoggerFactory.getLogger(LegacyApprovalSourceDispatcher.class).warn("APPROVAL_SOURCE_FAILED"); }
    catch (Exception ignored) { /* diagnostics must not affect the business result */ }
  }
}
