package com.gmweb.web;

import com.gmweb.model.RedeemCodeBatch;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.ScopeContextService;
import java.util.Objects;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

@Component
class RedeemBatchScope {
  private final AuthorizationService permissions;
  private final ScopeContextService scopes;

  RedeemBatchScope(AuthorizationService permissions, ScopeContextService scopes) {
    this.permissions = permissions;
    this.scopes = scopes;
  }

  Long issuanceEnvironment(Authentication authentication, boolean scoped) {
    if (!scoped) return null;
    Long gameId = TenantContext.gameId(), environmentId = TenantContext.environmentId();
    if (gameId == null || environmentId == null || TenantContext.zoneId() != null)
      throw new IllegalArgumentException("请先选择游戏和环境，再发行环境兑付批次");
    var environment = scopes.requireEnvironment(environmentId);
    if (!Objects.equals(environment.getGameId(), gameId) || !environment.isEnabled()
        || !"ACTIVE".equals(environment.getStatus()) || !scopes.requireGame(gameId).isEnabled())
      throw new IllegalArgumentException("当前游戏环境不可用于兑付批次");
    if (!permissions.hasResourcePermission(authentication, "redeem:manage", gameId, environmentId, null))
      throw denied();
    return environmentId;
  }

  boolean visible(Authentication authentication, String permission, RedeemCodeBatch batch) {
    Long environmentId = batch.getGameEnvironmentId();
    if (environmentId == null) return true;
    if (TenantContext.zoneId() != null || (TenantContext.environmentId() != null
        && !TenantContext.environmentId().equals(environmentId))) return false;
    var environment = scopes.findEnvironment(environmentId);
    if (environment == null) return false;
    Long gameId = environment.getGameId();
    return (TenantContext.gameId() == null || TenantContext.gameId().equals(gameId))
        && permissions.hasResourcePermission(authentication, permission, gameId, environmentId, null);
  }

  void require(Authentication authentication, String permission, RedeemCodeBatch batch) {
    if (!visible(authentication, permission, batch)) throw denied();
  }

  private static AccessDeniedException denied() {
    return new AccessDeniedException("兑换码批次超出当前授权范围");
  }
}
