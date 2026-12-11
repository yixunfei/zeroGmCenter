package com.gmweb.service;

import com.gmweb.repo.RedeemClaimRepository;
import com.gmweb.repo.RedeemClaimRepository.WorkItem;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.List;
import java.util.function.LongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Drains the claim outbox only when a deployment has enabled reward processing. */
@Component
@ConditionalOnProperty(name = "app.redeem.worker.enabled", havingValue = "true")
class RedeemRewardWorker {
  private static final Logger log = LoggerFactory.getLogger(RedeemRewardWorker.class);
  private static final PageRequest PAGE = PageRequest.of(0, 24);
  private final RedeemClaimRepository claims;
  private final RedeemRewardDispatchService dispatch;
  private final ObjectProvider<RedeemRewardGateway> gateways;
  private long lastDispatch;
  private long lastReconciliation;

  RedeemRewardWorker(RedeemClaimRepository claims, RedeemRewardDispatchService dispatch,
      ObjectProvider<RedeemRewardGateway> gateways) {
    this.claims = claims;
    this.dispatch = dispatch;
    this.gateways = gateways;
  }

  @Scheduled(fixedDelayString = "${app.redeem.worker.dispatch-delay-ms:5000}")
  public void deliver() {
    if (gateways.getIfUnique() == null) return;
    lastDispatch = run(claims.pendingDelivery(lastDispatch, PAGE), dispatch::dispatch);
  }

  @Scheduled(fixedDelayString = "${app.redeem.worker.reconcile-delay-ms:30000}")
  public void reconcile() {
    if (gateways.getIfUnique() == null) return;
    Instant cutoff = RedeemRewardLedger.reconciliationCutoff(Instant.now());
    lastReconciliation = run(claims.pendingReconciliation(lastReconciliation, cutoff, PAGE), dispatch::reconcile);
  }

  private long run(List<WorkItem> page, LongFunction<String> action) {
    for (WorkItem item : page) {
      var previous = TenantContext.snapshot();
      try {
        TenantContext.clear();
        TenantContext.set(item.getTenantId());
        action.apply(item.getId());
      } catch (RuntimeException failure) {
        log.warn("Redeem claim {} in tenant {} could not advance ({})", item.getId(), item.getTenantId(),
            failure.getClass().getSimpleName());
      } finally {
        previous.restore();
      }
    }
    return page.size() < PAGE.getPageSize() ? 0 : page.get(page.size() - 1).getId();
  }
}
