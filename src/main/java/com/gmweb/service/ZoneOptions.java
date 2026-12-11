package com.gmweb.service;

import com.gmweb.repo.ZoneRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.util.List;
import java.util.Locale;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/** Supplies a minimal set of zone choices for the selected scope. */
@Service
public class ZoneOptions {
  private final ZoneRepository zones;
  private final ScopeContextService scopes;
  private final AuthorizationService authorization;

  public record Option(String id, String name) {}

  public ZoneOptions(ZoneRepository zones, ScopeContextService scopes, AuthorizationService authorization) {
    this.zones = zones;
    this.scopes = scopes;
    this.authorization = authorization;
  }

  public List<Option> search(String search, Authentication actor) {
    var selected = TenantContext.snapshot();
    if (selected.gameId() == null) throw new IllegalArgumentException("请选择游戏后查询区服");
    if (!authorization.hasResourcePermission(actor, "config:read", selected.gameId(), selected.environmentId(), selected.zoneId()))
      throw new AccessDeniedException("缺少当前范围的区服查看权限");
    if (!scopes.requireGame(selected.gameId()).isEnabled()
        || (selected.environmentId() != null && !scopes.requireEnvironment(selected.environmentId()).isEnabled()))
      throw new IllegalArgumentException("游戏或环境已停用");
    String term = search.strip();
    if (term.length() > 100) throw new IllegalArgumentException("区服搜索最多 100 个字符");
    String pattern = "%" + term.toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    return zones.searchForSelection(selected.tenantId(), selected.gameId(), selected.environmentId(), selected.zoneId(),
        exactId(term), pattern, PageRequest.of(0, 50)).stream()
        .map(zone -> new Option(zone.getId().toString(), zone.getName())).toList();
  }

  private static Long exactId(String term) {
    if (!term.matches("[0-9]{1,19}")) return null;
    try {
      return Long.valueOf(term);
    } catch (NumberFormatException tooLarge) {
      return null;
    }
  }
}
