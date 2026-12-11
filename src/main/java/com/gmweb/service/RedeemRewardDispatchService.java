package com.gmweb.service;

import com.gmweb.model.RedeemClaim;
import com.gmweb.repo.RedeemClaimRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.service.RedeemRewardGateway.Binding;
import com.gmweb.service.RedeemRewardGateway.Receipt;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Sends the durable intent once and reconciles uncertainty through the same game binding. */
@Service
public class RedeemRewardDispatchService {
  private final RedeemClaimRepository claims;
  private final RedeemRewardLedger ledger;
  private final ScopeContextService scopes;
  private final ObjectProvider<RedeemRewardGateway> gateways;

  public RedeemRewardDispatchService(RedeemClaimRepository claims, RedeemRewardLedger ledger, ScopeContextService scopes,
      ObjectProvider<RedeemRewardGateway> gateways) {
    this.claims = claims;
    this.ledger = ledger;
    this.scopes = scopes;
    this.gateways = gateways;
  }

  public String dispatch(long claimId) {
    requireStandalone();
    RedeemClaim row = read(claimId);
    if (!RedeemClaim.RESERVED.equals(row.getStatus()) || !scopes.loadTenant(row.getTenantId()).acceptsWrites())
      return row.getStatus();
    return inClaimScope(row, () -> dispatch(row));
  }

  private String dispatch(RedeemClaim row) {
    Binding binding = binding(row);
    if (binding == null) return row.getStatus();
    String stamp = binding.stamp();
    if (!validStamp(stamp)) return row.getStatus();
    var delivery = ledger.start(row.getId(), stamp);
    if (delivery == null) return read(row.getId()).getStatus();
    Receipt receipt = remote(() -> binding.grant(delivery));
    return RedeemRewardLedger.matches(delivery, receipt) ? ledger.settle(row, receipt) : ledger.markUnknown(delivery);
  }

  public String reconcile(long claimId) {
    requireStandalone();
    RedeemClaim row = read(claimId);
    if (!RedeemRewardLedger.readyForReconciliation(row, Instant.now())) return row.getStatus();
    return inClaimScope(row, () -> reconcile(row));
  }

  private String reconcile(RedeemClaim row) {
    var delivery = RedeemRewardLedger.delivery(row);
    String status = ledger.markUnknown(delivery);
    if (!RedeemClaim.UNKNOWN.equals(status)) return status;
    Binding binding = binding(row);
    if (binding == null || row.getDeliveryBindingStamp() == null || !row.getDeliveryBindingStamp().equals(binding.stamp()))
      return status;
    Receipt receipt = remote(() -> binding.inspect(delivery));
    return RedeemRewardLedger.matches(delivery, receipt) ? ledger.settle(row, receipt) : status;
  }

  private Binding binding(RedeemClaim row) {
    var game = scopes.requireGame(row.getGameId());
    var environment = scopes.requireEnvironment(row.getEnvironmentId());
    if (!game.isEnabled() || !environment.isEnabled() || !"ACTIVE".equals(environment.getStatus())
        || !Objects.equals(environment.getGameId(), row.getGameId())) return null;
    RedeemRewardGateway gateway = gateways.getIfUnique();
    return gateway == null ? null : gateway.resolve(row.getTenantId(), row.getGameId(), row.getEnvironmentId());
  }

  private static boolean validStamp(String stamp) {
    return stamp != null && !stamp.isBlank() && stamp.length() <= 128 && stamp.chars().noneMatch(Character::isISOControl);
  }

  private RedeemClaim read(long claimId) {
    return claims.findByTenantIdAndId(TenantContext.require(), claimId)
        .orElseThrow(() -> new IllegalArgumentException("兑换记录不存在"));
  }

  private static String inClaimScope(RedeemClaim row, Supplier<String> action) {
    var previous = TenantContext.snapshot();
    try {
      TenantContext.setGame(row.getGameId());
      TenantContext.setEnvironment(row.getEnvironmentId());
      TenantContext.setZone(null);
      return action.get();
    } finally {
      previous.restore();
    }
  }

  private static Receipt remote(Supplier<Receipt> action) {
    try {
      return action.get();
    } catch (RuntimeException failure) {
      // A transport error cannot establish that the game did not grant the reward.
      return null;
    }
  }

  private static void requireStandalone() {
    if (TransactionSynchronizationManager.isSynchronizationActive())
      throw new IllegalStateException("Reward delivery requires a standalone worker invocation");
  }
}
