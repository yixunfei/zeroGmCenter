package com.gmweb.service;

import com.gmweb.model.RedeemClaim;
import com.gmweb.repo.RedeemClaimRepository;
import com.gmweb.repo.RedeemCodeBatchRepository;
import com.gmweb.repo.RedeemCodeRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.service.RedeemRewardGateway.Delivery;
import com.gmweb.service.RedeemRewardGateway.Outcome;
import com.gmweb.service.RedeemRewardGateway.Receipt;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Persists dispatch ownership and settles verified receipts using the batch and code locks. */
@Service
class RedeemRewardLedger {
  private static final Duration DISPATCH_GRACE = Duration.ofMinutes(1);
  private final RedeemClaimRepository claims;
  private final RedeemCodeRepository codes;
  private final RedeemCodeBatchRepository batches;
  private final AuditService audit;

  RedeemRewardLedger(RedeemClaimRepository claims, RedeemCodeRepository codes, RedeemCodeBatchRepository batches,
      AuditService audit) {
    this.claims = claims;
    this.codes = codes;
    this.batches = batches;
    this.audit = audit;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public Delivery start(long claimId, String stamp) {
    var row = lock(claimId);
    if (!RedeemClaim.RESERVED.equals(row.getStatus())) return null;
    row.setDeliveryBindingStamp(stamp);
    row.setOperationId(UUID.randomUUID().toString());
    row.setDispatchedAt(Instant.now());
    row.setStatus(RedeemClaim.DISPATCHING);
    record(row, "REDEEM_DELIVERY_STARTED");
    return delivery(row);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public String markUnknown(Delivery delivery) {
    var row = lock(delivery.claimId());
    if (Objects.equals(row.getOperationId(), delivery.operationId()) && RedeemClaim.DISPATCHING.equals(row.getStatus())) {
      row.setStatus(RedeemClaim.UNKNOWN);
      record(row, "REDEEM_DELIVERY_UNKNOWN");
    }
    return row.getStatus();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public String settle(RedeemClaim candidate, Receipt receipt) {
    long tenant = TenantContext.require();
    var batch = batches.lockBatch(tenant, candidate.getBatchId()).orElseThrow();
    var code = codes.lockCode(tenant, candidate.getCodeId(), batch.getId()).orElseThrow();
    var row = lock(candidate.getId());
    if (!pending(row) || !matches(row, receipt)) return row.getStatus();
    if (code.getReservedCount() <= 0) throw new IllegalStateException("Missing reserved use for redeem claim");
    Instant now = Instant.now();
    code.setReservedCount(code.getReservedCount() - 1);
    if (receipt.outcome() == Outcome.APPLIED) {
      code.setUsedCount(code.getUsedCount() + 1);
      code.setRedeemed(code.getUsedCount() >= code.getMaxUses());
      code.setLastRedeemedAt(now);
      row.setStatus(RedeemClaim.APPLIED);
    } else {
      row.setStatus(RedeemClaim.REJECTED);
    }
    row.setGameReceiptReference(receipt.reference());
    row.setSettledAt(now);
    record(row, receipt.outcome() == Outcome.APPLIED ? "REDEEM_DELIVERY_APPLIED" : "REDEEM_DELIVERY_REJECTED");
    return row.getStatus();
  }

  static Delivery delivery(RedeemClaim row) {
    return new Delivery(row.getTenantId(), row.getGameId(), row.getEnvironmentId(), row.getId(), row.getOperationId(),
        row.getPlayerRef(), row.getRewardKey(), row.getRewardVersion());
  }

  static boolean readyForReconciliation(RedeemClaim row, Instant now) {
    return RedeemClaim.UNKNOWN.equals(row.getStatus()) || (RedeemClaim.DISPATCHING.equals(row.getStatus())
        && row.getDispatchedAt() != null && !row.getDispatchedAt().isAfter(reconciliationCutoff(now)));
  }

  static Instant reconciliationCutoff(Instant now) {
    return now.minus(DISPATCH_GRACE);
  }

  static boolean matches(Delivery expected, Receipt receipt) {
    return receipt != null && expected.equals(receipt.delivery()) && receipt.outcome() != null
        && receipt.reference() != null && !receipt.reference().isBlank() && receipt.reference().length() <= 160
        && receipt.reference().chars().noneMatch(Character::isISOControl);
  }

  private static boolean matches(RedeemClaim row, Receipt receipt) {
    return row.getOperationId() != null && matches(delivery(row), receipt);
  }

  private static boolean pending(RedeemClaim row) {
    return RedeemClaim.DISPATCHING.equals(row.getStatus()) || RedeemClaim.UNKNOWN.equals(row.getStatus());
  }

  private RedeemClaim lock(long claimId) {
    return claims.lockClaim(TenantContext.require(), claimId)
        .orElseThrow(() -> new IllegalArgumentException("兑换记录不存在"));
  }

  private void record(RedeemClaim row, String action) {
    audit.record("redeem-worker", action, row.getId().toString(),
        "operationId=" + row.getOperationId() + ",environmentId=" + row.getEnvironmentId());
  }
}
