package com.gmweb.service;

import com.gmweb.model.GameEnvironment;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/** Resolves catalogue selections before mapping them to the configured mail adapter's reward. */
@Service
public class MailRewardAttachments {
  public static final String FIELD = "rewardAttachment";
  private static final Set<String> FIELDS = Set.of("environmentId", "itemId", "itemRevision", "catalogueStamp", "quantity");
  private final ScopeContextService scopes;
  private final GameItemOptions items;
  private final AuthorizationService authorization;

  public MailRewardAttachments(ScopeContextService scopes, GameItemOptions items, AuthorizationService authorization) {
    this.scopes = scopes;
    this.items = items;
    this.authorization = authorization;
  }

  public List<GameItemOptions.GrantOption> options(String query, Authentication actor) {
    return items.grantOptions(environment(actor), query, actor);
  }

  Map<String, Object> resolve(Object value) {
    if (!(value instanceof Map<?, ?> fields) || !FIELDS.equals(fields.keySet())
        || !(fields.get("environmentId") instanceof String environmentId)
        || !(fields.get("itemId") instanceof String id) || !GamePlayerLookup.validRevision(id) || !id.equals(id.strip())
        || !(fields.get("itemRevision") instanceof String revision) || !GamePlayerLookup.validRevision(revision)
        || !(fields.get("catalogueStamp") instanceof String stamp) || !stamp.matches("[a-f0-9]{64}"))
      throw new IllegalArgumentException("请从当前环境的物品目录选择邮件奖励");
    int quantity = quantity(fields.get("quantity"));
    var actor = SecurityContextHolder.getContext().getAuthentication();
    GameEnvironment environment = environment(actor);
    if (!environment.getId().toString().equals(environmentId))
      throw new IllegalArgumentException("物品来自其他环境，请重新选择");
    boolean matches = items.grantOptions(environment, id, actor).stream().anyMatch(option -> id.equals(option.id())
        && revision.equals(option.itemRevision()) && stamp.equals(option.catalogueStamp()));
    if (!matches) throw new IllegalArgumentException("物品或目录已变更，请重新选择和预览");
    return Map.of("itemId", id, "quantity", quantity);
  }

  private GameEnvironment environment(Authentication actor) {
    if (!authorization.hasTenantPermission(actor, "operations:submit"))
      throw new AccessDeniedException("需要租户范围的邮件提交权限");
    Long game = TenantContext.gameId();
    Long id = TenantContext.environmentId();
    if (game == null || id == null || TenantContext.zoneId() != null)
      throw new IllegalArgumentException("请选择游戏和环境后读取邮件奖励目录");
    var environment = scopes.requireEnvironment(id);
    if (!game.equals(environment.getGameId()) || !environment.isEnabled() || !"ACTIVE".equals(environment.getStatus())
        || !scopes.requireGame(game).isEnabled()) throw new IllegalArgumentException("游戏环境不可用");
    return environment;
  }

  private static int quantity(Object value) {
    try {
      if (!(value instanceof Number number)) throw new ArithmeticException();
      int amount = new BigDecimal(number.toString()).intValueExact();
      if (amount < 1 || amount > PlayerItemGrantCommand.MAX_QUANTITY) throw new ArithmeticException();
      return amount;
    } catch (NumberFormatException | ArithmeticException invalid) {
      throw new IllegalArgumentException("邮件奖励数量必须为 1 到 1000000 的整数");
    }
  }
}
