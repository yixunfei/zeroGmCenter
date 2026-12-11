package com.gmweb.routing;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.ScopePolicy.*;
import com.gmweb.security.TenantContext;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoutingContextService {
  private final GameRepository games;
  private final GameEnvironmentRepository environments;
  private final ZoneRepository zones;
  private final ProjectDimensionRepository dimensions;
  public RoutingContextService(GameRepository games, GameEnvironmentRepository environments, ZoneRepository zones, ProjectDimensionRepository dimensions) {
    this.games = games; this.environments = environments; this.zones = zones; this.dimensions = dimensions;
  }
  public record Resolved(Map<Dimension, String> selectors, Map<ScopeValue, String> values) {}
  public Game game(long id) {
    if (TenantContext.gameId() != null && TenantContext.gameId() != id) throw new IllegalArgumentException("数据集不属于当前选择的游戏");
    return games.findByTenantIdAndId(TenantContext.require(), id).filter(Game::isEnabled)
        .orElseThrow(() -> new IllegalArgumentException("游戏不存在或已禁用"));
  }
  public Resolved resolve(long gameId, Context context) {
    return resolve(gameId, context, true);
  }
  private Resolved resolve(long gameId, Context context, boolean checkSelection) {
    Game game = game(gameId);
    if (context == null) throw new IllegalArgumentException("请选择数据范围");
    if (checkSelection && TenantContext.zoneId() != null && !Objects.equals(TenantContext.zoneId(), context.zoneId()))
      throw new IllegalArgumentException("数据范围与当前选择的区服不一致");
    EnumMap<Dimension, String> selectors = new EnumMap<>(Dimension.class);
    EnumMap<ScopeValue, String> values = new EnumMap<>(ScopeValue.class);
    values.put(ScopeValue.GAME_KEY, game.getGameKey());
    Long environmentId = context.environmentId();
    if (context.zoneId() != null) {
      Zone zone = zones.findByTenantIdAndId(TenantContext.require(), context.zoneId()).filter(Zone::isEnabled)
          .orElseThrow(() -> new IllegalArgumentException("区服不存在或已禁用"));
      if (!Objects.equals(zone.getGameId(), gameId)) throw new IllegalArgumentException("区服不属于该游戏");
      if (environmentId != null && !Objects.equals(zone.getEnvironmentId(), environmentId)) throw new IllegalArgumentException("区服不属于该环境");
      environmentId = zone.getEnvironmentId();
      selectors.put(Dimension.ZONE, String.valueOf(zone.getId()));
      values.put(ScopeValue.ZONE_NAME, zone.getName()); values.put(ScopeValue.ZONE_ID, String.valueOf(zone.getId()));
    }
    if (checkSelection && TenantContext.environmentId() != null && !Objects.equals(TenantContext.environmentId(), environmentId))
      throw new IllegalArgumentException("数据范围与当前选择的环境不一致");
    if (environmentId != null) {
      GameEnvironment environment = environments.findByTenantIdAndId(TenantContext.require(), environmentId)
          .filter(GameEnvironment::isEnabled).orElseThrow(() -> new IllegalArgumentException("环境不存在或已禁用"));
      if (!Objects.equals(environment.getGameId(), gameId)) throw new IllegalArgumentException("环境不属于该游戏");
      selectors.put(Dimension.ENVIRONMENT, String.valueOf(environmentId));
      values.put(ScopeValue.ENVIRONMENT_KEY, environment.getEnvironmentKey());
    }
    dimension(gameId, "REGION", context.regionKey(), Dimension.REGION, ScopeValue.REGION_KEY, selectors, values);
    dimension(gameId, "CHANNEL", context.channelKey(), Dimension.CHANNEL, ScopeValue.CHANNEL_KEY, selectors, values);
    return new Resolved(Collections.unmodifiableMap(selectors), Collections.unmodifiableMap(values));
  }
  public void validate(long gameId, ScopePolicy policy) {
    if (policy == null) throw new IllegalArgumentException("请选择路由范围");
    resolve(gameId, configuredContext(policy), false);
  }
  private Context configuredContext(ScopePolicy policy) {
    String environment = exact(policy, Dimension.ENVIRONMENT), zone = exact(policy, Dimension.ZONE);
    return new Context(number(environment), exact(policy, Dimension.REGION), exact(policy, Dimension.CHANNEL), number(zone));
  }
  Optional<ScopePolicy> catalogScope(long gameId, ScopePolicy grant) {
    try {
      var resolved = resolve(gameId, configuredContext(grant), false);
      if (!grant.matches(resolved.selectors())) return Optional.empty();
      if (exact(grant, Dimension.ZONE) == null) return Optional.of(grant);
      String environment = resolved.selectors().get(Dimension.ENVIRONMENT);
      Map<Dimension, Selector> selectors = new EnumMap<>(grant.selectors());
      selectors.put(Dimension.ENVIRONMENT, environment == null
          ? new Selector(Mode.UNSCOPED, null) : new Selector(Mode.EXACT, environment));
      return Optional.of(new ScopePolicy(selectors));
    } catch (IllegalArgumentException unavailable) {
      return Optional.empty();
    }
  }
  public List<ProjectDimension> dimensions(long gameId) { game(gameId); return dimensions.findByTenantIdAndGameId(TenantContext.require(), gameId); }
  public record GameOption(long id, String name) {}
  public record ScopeOption(String value, String label) {}
  List<GameOption> gameOptions(Set<Long> gameIds) {
    if (gameIds.isEmpty()) return List.of();
    return games.findByTenantIdAndEnabledTrueAndIdInOrderByNameAscIdAsc(TenantContext.require(), gameIds).stream()
        .map(game -> new GameOption(game.getId(), game.getName())).toList();
  }
  public Map<Dimension, List<ScopeOption>> options(long gameId) {
    return options(gameId, List.of(new ScopePolicy(Map.of())));
  }
  Map<Dimension, List<ScopeOption>> options(long gameId, List<ScopePolicy> scopes) {
    game(gameId);
    long tenant = TenantContext.require();
    Map<Dimension, List<ScopeOption>> result = new EnumMap<>(Dimension.class);
    result.put(Dimension.ENVIRONMENT, environments.findByTenantIdAndGameIdOrderByIdAsc(tenant, gameId).stream()
        .filter(GameEnvironment::isEnabled)
        .filter(item -> includes(scopes, Dimension.ENVIRONMENT, item.getId().toString()))
        .map(item -> new ScopeOption(item.getId().toString(), item.getName())).toList());
    result.put(Dimension.ZONE, zones.findByTenantIdAndGameIdOrderBySortOrderAscIdAsc(tenant, gameId).stream()
        .filter(Zone::isEnabled)
        .filter(item -> scopes.stream().anyMatch(scope ->
            scope.selectors().get(Dimension.ZONE).matches(item.getId().toString())
                && scope.selectors().get(Dimension.ENVIRONMENT).matches(Objects.toString(item.getEnvironmentId(), null))))
        .map(item -> new ScopeOption(item.getId().toString(), item.getName())).toList());
    List<ProjectDimension> configured = dimensions(gameId);
    for (Dimension dimension : List.of(Dimension.REGION, Dimension.CHANNEL))
      result.put(dimension, configured.stream().filter(item -> item.getKind().equals(dimension.name()))
          .filter(item -> includes(scopes, dimension, item.getKey()))
          .map(item -> new ScopeOption(item.getKey(), item.getName())).toList());
    return result;
  }
  private boolean includes(List<ScopePolicy> scopes, Dimension dimension, String value) {
    return scopes.stream().anyMatch(scope -> scope.selectors().get(dimension).matches(value));
  }
  @Transactional public ProjectDimension createDimension(long gameId, String kind, String key, String name) {
    game(gameId);
    if (!Set.of("REGION", "CHANNEL").contains(kind) || key == null || !key.matches("[a-zA-Z0-9_-]{1,80}")
        || name == null || name.isBlank() || name.length() > 120) throw new IllegalArgumentException("地区/渠道名称或标识格式无效");
    if (dimensions.existsByTenantIdAndGameIdAndKindAndKey(TenantContext.require(), gameId, kind, key)) throw new IllegalArgumentException("标识已存在");
    ProjectDimension item = new ProjectDimension();
    item.setTenantId(TenantContext.require()); item.setGameId(gameId); item.setKind(kind); item.setKey(key); item.setName(name);
    return dimensions.save(item);
  }
  private void dimension(long game, String kind, String key, Dimension dimension, ScopeValue value,
      Map<Dimension, String> selectors, Map<ScopeValue, String> values) {
    if (key == null || key.isBlank()) return;
    if (!dimensions.existsByTenantIdAndGameIdAndKindAndKey(TenantContext.require(), game, kind, key))
      throw new IllegalArgumentException("地区/渠道不属于当前游戏");
    selectors.put(dimension, key); values.put(value, key);
  }
  private String exact(ScopePolicy policy, Dimension dimension) {
    Selector selector = policy.selectors().get(dimension);
    return selector.mode() == Mode.EXACT ? selector.value() : null;
  }
  private Long number(String value) {
    try { return value == null ? null : Long.valueOf(value); }
    catch (NumberFormatException e) { throw new IllegalArgumentException("环境/区服范围必须为有效选择"); }
  }
}
