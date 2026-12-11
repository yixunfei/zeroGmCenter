package com.gmweb.service;

import com.gmweb.model.DataSource;
import com.gmweb.model.DataSourceRoute;
import com.gmweb.model.Game;
import com.gmweb.model.GameEnvironment;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.DataSourceRouteRepository;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Resolves scoped data-source routes without crossing tenant/game/environment boundaries. */
@Service
public class DataSourceRouteService {
  private static final Set<String> ROLES = Set.of("PRIMARY", "BACKUP");
  private static final Set<String> HEALTH = Set.of("UNKNOWN", "HEALTHY", "DEGRADED", "UNHEALTHY", "UNAVAILABLE");
  private final DataSourceRouteRepository routes;
  private final DataSourceRepository sources;
  private final GameRepository games;
  private final GameEnvironmentRepository environments;
  private final ZoneRepository zones;
  private final DataSourceConnectorRegistry connectors;
  private final DataSourceExecutionService execution;
  private final AuditService audit;

  public DataSourceRouteService(DataSourceRouteRepository routes, DataSourceRepository sources, GameRepository games,
      GameEnvironmentRepository environments, ZoneRepository zones, DataSourceConnectorRegistry connectors,
      DataSourceExecutionService execution, AuditService audit) {
    this.routes = routes;
    this.sources = sources;
    this.games = games;
    this.environments = environments;
    this.zones = zones;
    this.connectors = connectors;
    this.execution = execution;
    this.audit = audit;
  }

  private long tenant() { return TenantContext.require(); }

  public List<DataSourceRoute> list(Long gameId, Long environmentId, Long zoneId, String purpose) {
    List<DataSourceRoute> value = routes.findByTenantIdOrderByIdAsc(tenant());
    return value.stream().filter(x -> gameId == null || Objects.equals(x.getGameId(), gameId))
        .filter(route -> !ServerSourceRoutes.canonical(route))
        .filter(x -> environmentId == null || Objects.equals(x.getEnvironmentId(), environmentId))
        .filter(x -> zoneId == null || Objects.equals(x.getZoneId(), zoneId))
        .filter(x -> purpose == null || purpose.isBlank() || x.getPurpose().equalsIgnoreCase(purpose))
        .filter(x -> sources.findByTenantIdAndId(tenant(), x.getDataSourceId()).filter(source -> !isManaged(source)).isPresent()).toList();
  }

  @Transactional
  public DataSourceRoute save(Long id, Map<String, Object> body, String actor) {
    DataSourceRoute route = id == null ? new DataSourceRoute() : get(id);
    route.setTenantId(tenant());
    route.setDataSourceId(longValue(body, "dataSourceId", route.getDataSourceId()));
    route.setGameId(nullableLong(body, "gameId", route.getGameId()));
    route.setEnvironmentId(nullableLong(body, "environmentId", route.getEnvironmentId()));
    route.setZoneId(nullableLong(body, "zoneId", route.getZoneId()));
    route.setRouteKey(text(body, "routeKey", route.getRouteKey(), 120));
    route.setPurpose(text(body, "purpose", route.getPurpose(), 40).toUpperCase(Locale.ROOT));
    route.setRole(text(body, "role", route.getRole(), 20).toUpperCase(Locale.ROOT));
    route.setPriority(intValue(body, "priority", route.getPriority()));
    route.setWeight(intValue(body, "weight", route.getWeight() == 0 ? 100 : route.getWeight()));
    if (body.containsKey("enabled")) route.setEnabled(Boolean.parseBoolean(String.valueOf(body.get("enabled"))));
    validate(route);
    if (id == null && routes.existsByTenantIdAndGameIdAndEnvironmentIdAndZoneIdAndPurposeAndRole(tenant(), route.getGameId(), route.getEnvironmentId(), route.getZoneId(), route.getPurpose(), route.getRole())) {
      throw new IllegalArgumentException("A route with this scope and role already exists");
    }
    DataSourceRoute saved = routes.save(route);
    audit.record(actor, id == null ? "DATA_SOURCE_ROUTE_CREATED" : "DATA_SOURCE_ROUTE_UPDATED", String.valueOf(saved.getId()), routeSummary(saved));
    return saved;
  }

  @Transactional
  public DataSourceRoute toggle(long id, boolean enabled, String actor) {
    DataSourceRoute route = get(id);
    route.setEnabled(enabled);
    route.setUpdatedAt(Instant.now());
    DataSourceRoute saved = routes.save(route);
    audit.record(actor, "DATA_SOURCE_ROUTE_TOGGLED", String.valueOf(id), "enabled=" + enabled);
    return saved;
  }

  @Transactional
  public void delete(long id, String actor) {
    DataSourceRoute route = get(id);
    routes.delete(route);
    audit.record(actor, "DATA_SOURCE_ROUTE_DELETED", String.valueOf(id), routeSummary(route));
  }

  public DataSourceRoute get(long id) {
    DataSourceRoute route = routes.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Data source route not found"));
    if (ServerSourceRoutes.canonical(route))
      throw new IllegalArgumentException("请在区服管理中查看区服数据源绑定");
    sources.findByTenantIdAndId(tenant(), route.getDataSourceId())
        .filter(source -> !isManaged(source))
        .orElseThrow(() -> new IllegalArgumentException("托管连接请使用数据平台路由管理页面"));
    return route;
  }

  /** Returns the best enabled route for the current tenant scope and purpose. */
  public Optional<DataSourceRoute> resolve(String purpose) {
    Long game = TenantContext.gameId();
    Long environment = TenantContext.environmentId();
    Long zone = TenantContext.zoneId();
    String desired = purpose == null || purpose.isBlank() ? "DEFAULT" : purpose.toUpperCase(Locale.ROOT);
    boolean zoneBinding = ServerSourceRoutes.PURPOSE.equals(desired);
    return routes.findByTenantIdAndPurposeOrderByPriorityAsc(tenant(), desired).stream()
        .filter(DataSourceRoute::isEnabled)
        .filter(route -> !zoneBinding || (ServerSourceRoutes.canonical(route) && Objects.equals(route.getGameId(), game)
            && Objects.equals(route.getEnvironmentId(), environment)))
        .filter(route -> sources.findByTenantIdAndId(tenant(), route.getDataSourceId())
            .filter(source -> !isManaged(source) && (!zoneBinding || source.isEnabled())).isPresent())
        .filter(x -> matchesScope(x, game, environment, zone))
        .sorted(Comparator.comparingInt((DataSourceRoute x) -> specificity(x, game, environment, zone)).reversed()
            .thenComparingInt(DataSourceRoute::getPriority)
            .thenComparingInt(x -> "PRIMARY".equals(x.getRole()) ? 0 : 1)
            .thenComparing(DataSourceRoute::getId))
        .findFirst();
  }

  /** Tests the selected source and persists route-specific health, including unavailable connectors. */
  @Transactional
  public Map<String, Object> test(long id, String actor) {
    DataSourceRoute route = get(id);
    long started = System.currentTimeMillis();
    DataSource source = sources.findByTenantIdAndId(tenant(), route.getDataSourceId()).filter(item -> !isManaged(item))
        .orElseThrow(() -> new IllegalArgumentException("Data source not found"));
    Map<String, Object> result;
    try {
      DataSourceConnectorCapability capability = capability(source);
      if (!capability.available()) throw new ConnectorUnavailableException(capability.reason());
      result = execution.testConnection(source.getId(), actor);
      boolean success = Boolean.TRUE.equals(result.get("success"));
      markHealth(route, success ? "HEALTHY" : "UNHEALTHY", result.get("error"), (int) (System.currentTimeMillis() - started));
      result = new LinkedHashMap<>(result);
      result.put("routeId", id);
      result.put("healthStatus", route.getHealthStatus());
      result.put("connectorStatus", capability.status());
    } catch (ConnectorUnavailableException e) {
      markHealth(route, "UNAVAILABLE", e.getMessage(), (int) (System.currentTimeMillis() - started));
      result = new LinkedHashMap<>(Map.of("success", false, "routeId", id, "healthStatus", "UNAVAILABLE", "connectorStatus", "UNAVAILABLE", "error", e.getMessage()));
      audit.record(actor, "DATA_SOURCE_ROUTE_TEST_UNAVAILABLE", String.valueOf(id), e.getMessage());
    }
    return result;
  }

  public Map<String, Object> health(long id) {
    DataSourceRoute route = get(id);
    return Map.of("routeId", id, "healthStatus", route.getHealthStatus(), "lastTestedAt", Objects.toString(route.getLastTestedAt(), ""),
        "lastSuccessAt", Objects.toString(route.getLastSuccessAt(), ""), "latencyMs", Objects.toString(route.getLatencyMs(), ""),
        "lastError", Objects.toString(route.getLastError(), ""), "consecutiveFailures", route.getConsecutiveFailures());
  }

  public DataSourceConnectorCapability capability(DataSource source) {
    return connectors.require("SQL_READONLY".equalsIgnoreCase(source.getSourceType()) ? source.getDatabaseType() : "HTTP_JSON");
  }

  private boolean isManaged(DataSource source) { return "MANAGED".equalsIgnoreCase(Objects.toString(source.getSourceType(), "")); }

  private boolean matchesScope(DataSourceRoute route, Long game, Long environment, Long zone) {
    return (route.getGameId() == null || Objects.equals(route.getGameId(), game))
        && (route.getEnvironmentId() == null || Objects.equals(route.getEnvironmentId(), environment))
        && (route.getZoneId() == null || Objects.equals(route.getZoneId(), zone));
  }

  private int specificity(DataSourceRoute route, Long game, Long environment, Long zone) {
    int score = route.getGameId() != null && Objects.equals(route.getGameId(), game) ? 1 : 0;
    score += route.getEnvironmentId() != null && Objects.equals(route.getEnvironmentId(), environment) ? 2 : 0;
    score += route.getZoneId() != null && Objects.equals(route.getZoneId(), zone) ? 4 : 0;
    return score;
  }

  private void validate(DataSourceRoute route) {
    if (ServerSourceRoutes.PURPOSE.equals(route.getPurpose()))
      throw new IllegalArgumentException("请在区服管理中编辑区服数据源绑定");
    if (route.getDataSourceId() == null || sources.findByTenantIdAndId(tenant(), route.getDataSourceId()).isEmpty()) throw new IllegalArgumentException("dataSourceId must reference a source in this tenant");
    if (route.getRouteKey() == null || route.getRouteKey().isBlank() || !route.getRouteKey().matches("[A-Za-z0-9_.:-]{1,120}")) throw new IllegalArgumentException("routeKey is invalid");
    if (!ROLES.contains(route.getRole())) throw new IllegalArgumentException("role must be PRIMARY or BACKUP");
    if (route.getPriority() < 0 || route.getPriority() > 100000) throw new IllegalArgumentException("priority is out of range");
    if (route.getWeight() < 1 || route.getWeight() > 100) throw new IllegalArgumentException("weight must be between 1 and 100");
    if (route.getHealthStatus() == null || !HEALTH.contains(route.getHealthStatus())) route.setHealthStatus("UNKNOWN");
    if (route.getGameId() != null && games.findByTenantIdAndId(tenant(), route.getGameId()).isEmpty()) throw new IllegalArgumentException("gameId is not available in this tenant");
    if (route.getEnvironmentId() != null) {
      GameEnvironment environment = environments.findByTenantIdAndId(tenant(), route.getEnvironmentId()).orElseThrow(() -> new IllegalArgumentException("environmentId is not available in this tenant"));
      if (route.getGameId() != null && !route.getGameId().equals(environment.getGameId())) throw new IllegalArgumentException("environmentId does not belong to gameId");
      route.setGameId(environment.getGameId());
    }
    if (route.getZoneId() != null && zones.findByTenantIdAndId(tenant(), route.getZoneId()).isEmpty()) throw new IllegalArgumentException("zoneId is not available in this tenant");
    DataSource source = sources.findByTenantIdAndId(tenant(), route.getDataSourceId()).filter(item -> !isManaged(item))
        .orElseThrow(() -> new IllegalArgumentException("托管连接请使用数据平台路由管理页面"));
    DataSourceConnectorCapability capability = capability(source);
    if (!capability.available() && route.isEnabled()) throw new IllegalArgumentException(capability.reason());
  }

  private void markHealth(DataSourceRoute route, String status, Object error, int latency) {
    route.setHealthStatus(status);
    route.setLastTestedAt(Instant.now());
    route.setLatencyMs(latency);
    route.setLastError(error == null ? null : String.valueOf(error).substring(0, Math.min(500, String.valueOf(error).length())));
    if ("HEALTHY".equals(status)) { route.setLastSuccessAt(Instant.now()); route.setConsecutiveFailures(0); }
    else route.setConsecutiveFailures(route.getConsecutiveFailures() + 1);
    route.setUpdatedAt(Instant.now());
    routes.save(route);
  }

  private String routeSummary(DataSourceRoute route) { return "routeKey=" + route.getRouteKey() + ",purpose=" + route.getPurpose() + ",role=" + route.getRole(); }
  private static String text(Map<String, Object> body, String key, String current, int max) { String value = body.containsKey(key) ? Objects.toString(body.get(key), "") : current; if (value == null || value.isBlank() || value.length() > max) throw new IllegalArgumentException(key + " is required"); return value.trim(); }
  private static long longValue(Map<String, Object> body, String key, Long current) { Object value = body.get(key); if (value == null && current != null) return current; try { return Long.parseLong(String.valueOf(value)); } catch (Exception e) { throw new IllegalArgumentException(key + " is required"); } }
  private static Long nullableLong(Map<String, Object> body, String key, Long current) { if (!body.containsKey(key)) return current; Object value = body.get(key); return value == null || String.valueOf(value).isBlank() ? null : Long.valueOf(String.valueOf(value)); }
  private static int intValue(Map<String, Object> body, String key, int current) { if (!body.containsKey(key)) return current; try { return Integer.parseInt(String.valueOf(body.get(key))); } catch (Exception e) { throw new IllegalArgumentException(key + " must be an integer"); } }
  private static class ConnectorUnavailableException extends RuntimeException { ConnectorUnavailableException(String message) { super(message); } }
}
