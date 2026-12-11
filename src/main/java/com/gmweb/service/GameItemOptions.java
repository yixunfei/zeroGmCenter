package com.gmweb.service;

import com.gmweb.model.GameEnvironment;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/** Reads item names and identifiers from a registered game catalogue. */
@Service
public class GameItemOptions {
  private final DynamicApiExecutionService modules;
  private final ScopeContextService scopes;
  private final AuthorizationService authorization;

  public record Option(String id, String name) {}
  public record GrantOption(String id, String name, String itemRevision, String catalogueStamp) {}
  private record CatalogueItem(String id, String name, String revision) {}

  public GameItemOptions(DynamicApiExecutionService modules, ScopeContextService scopes, AuthorizationService authorization) {
    this.modules = modules;
    this.scopes = scopes;
    this.authorization = authorization;
  }

  public Mono<List<Option>> search(String module, String input, Authentication actor) {
    var selected = TenantContext.snapshot();
    Long gameId = selected.gameId();
    Long environmentId = selected.environmentId();
    if (gameId == null || environmentId == null || selected.zoneId() != null)
      throw new IllegalArgumentException("请选择游戏和环境后读取物品目录");
    if (!authorization.hasResourcePermission(actor, "module:execute", gameId, environmentId, null))
      throw new AccessDeniedException("缺少当前环境的物品目录读取权限");
    var environment = scopes.requireEnvironment(environmentId);
    if (!scopes.requireGame(gameId).isEnabled() || !environment.isEnabled() || !"ACTIVE".equals(environment.getStatus())
        || !gameId.equals(environment.getGameId()))
      throw new IllegalArgumentException("游戏环境不可用");
    return modules.readItemCatalogue(module, Map.of("gameId", gameId.toString(),
        "environmentId", environmentId.toString(), "q", searchTerm(input, 100)))
        .map(result -> project(result, gameId, environmentId).stream().map(item -> new Option(item.id(), item.name())).toList());
  }

  List<GrantOption> grantOptions(GameEnvironment environment, String input, Authentication actor) {
    requireGrantCatalogue(environment, actor);
    Long binding = environment.getPlayerItemCatalogueBindingId();
    if (binding == null) throw new IllegalArgumentException("当前环境尚未配置发奖物品目录");
    var prepared = modules.prepareItemCatalogue(binding);
    String query = searchTerm(input, 200);
    Map<?, ?> result;
    try {
      result = prepared.read(Map.of("gameId", environment.getGameId().toString(), "environmentId",
          environment.getId().toString(), "q", query)).block(Duration.ofSeconds(6));
    } catch (RuntimeException failure) {
      throw new OperationConflictException("无法读取发奖物品目录，请重试");
    }
    GameEnvironment current = scopes.requireEnvironment(environment.getId());
    requireGrantCatalogue(current, actor);
    if (current.getVersion() != environment.getVersion() || !Objects.equals(binding, current.getPlayerItemCatalogueBindingId())
        || !prepared.stamp().equals(currentStamp(binding))) throw new OperationConflictException("发奖物品目录已变更，请重新选择");
    return project(result, environment.getGameId(), environment.getId()).stream().map(item -> {
      if (item.revision() == null || !item.id().equals(item.id().strip())) throw invalidCatalogue();
      return new GrantOption(item.id(), item.name(), item.revision(), prepared.stamp());
    }).toList();
  }

  private void requireGrantCatalogue(GameEnvironment environment, Authentication actor) {
    if (!authorization.hasResourcePermission(actor, "module:execute", environment.getGameId(), environment.getId(), null))
      throw new AccessDeniedException("缺少当前环境的物品目录读取权限");
  }

  private String currentStamp(long id) {
    try {
      return modules.prepareItemCatalogue(id).stamp();
    } catch (IllegalArgumentException changed) {
      return null;
    }
  }

  private static String searchTerm(String input, int limit) {
    String search = input.strip();
    if (search.length() > limit || search.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("请输入有效的物品搜索词");
    return search;
  }

  private static List<CatalogueItem> project(Map<?, ?> result, long gameId, long environmentId) {
    if (result == null || !Long.toString(gameId).equals(String.valueOf(result.get("gameId")))
        || !Long.toString(environmentId).equals(String.valueOf(result.get("environmentId")))
        || !(result.get("items") instanceof List<?> items))
      throw invalidCatalogue();
    var ids = new HashSet<String>();
    List<CatalogueItem> options = new ArrayList<>();
    for (Object value : items.subList(0, Math.min(items.size(), 50))) {
      if (!(value instanceof Map<?, ?> item) || !(item.get("itemId") instanceof String id)
          || !(item.get("name") instanceof String name) || !text(id, 200) || !text(name, 200) || !ids.add(id))
        throw invalidCatalogue();
      String revision = item.get("itemRevision") instanceof String valueRevision && GamePlayerLookup.validRevision(valueRevision)
          ? valueRevision : null;
      options.add(new CatalogueItem(id, name, revision));
    }
    return List.copyOf(options);
  }

  private static boolean text(String value, int limit) {
    return !value.isBlank() && value.length() <= limit && value.chars().noneMatch(Character::isISOControl);
  }

  private static OperationConflictException invalidCatalogue() {
    return new OperationConflictException("物品目录回执缺少有效范围、标识或名称");
  }
}
