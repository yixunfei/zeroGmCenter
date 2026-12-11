package com.gmweb.service;

import com.gmweb.model.DataSourceRoute;
import com.gmweb.model.Zone;
import com.gmweb.repo.DataSourceRouteRepository;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

/** Reads the server data source choices from scoped primary and backup routes. */
@Service
public class ServerSourceRoutes {
  public static final String PURPOSE = "ZONE_SERVER_BINDING";
  private static final String PRIMARY = "PRIMARY";
  private static final String BACKUP = "BACKUP";
  private final DataSourceRouteRepository routes;
  private final DataSourceRepository sources;

  public ServerSourceRoutes(DataSourceRouteRepository routes, DataSourceRepository sources) {
    this.routes = routes;
    this.sources = sources;
  }

  Zone populate(Zone zone) {
    populate(List.of(zone));
    return zone;
  }

  void populate(List<Zone> zones) {
    if (zones.isEmpty()) return;
    Map<Long, Zone> byId = new LinkedHashMap<>();
    for (Zone zone : zones) {
      zone.setPrimaryDataSourceId(null);
      zone.setBackupDataSourceId(null);
      byId.put(zone.getId(), zone);
    }
    for (DataSourceRoute route : routes.findByTenantIdAndPurposeAndZoneIdInOrderByIdAsc(
        TenantContext.require(), PURPOSE, byId.keySet())) {
      Zone zone = byId.get(route.getZoneId());
      if (!key(zone).equals(route.getRouteKey()) || !Objects.equals(zone.getGameId(), route.getGameId())
          || !Objects.equals(zone.getEnvironmentId(), route.getEnvironmentId())) continue;
      if (PRIMARY.equals(route.getRole())) zone.setPrimaryDataSourceId(route.getDataSourceId());
      if (BACKUP.equals(route.getRole())) zone.setBackupDataSourceId(route.getDataSourceId());
    }
  }

  /** The caller owns the zone write lock or is inserting the zone in the same transaction. */
  void replace(Zone zone) {
    // Serialize binding with deletion of a source, using a consistent order for primary and backup.
    Stream.of(zone.getPrimaryDataSourceId(), zone.getBackupDataSourceId()).filter(Objects::nonNull).sorted().forEach(id ->
        sources.lockByTenantAndId(zone.getTenantId(), id)
            .filter(source -> source.isEnabled() && !"MANAGED".equalsIgnoreCase(source.getSourceType()))
            .orElseThrow(() -> new OperationConflictException("拟绑定数据源已变更，请重新预览")));
    var existing = routes.findByTenantIdAndPurposeAndZoneIdInOrderByIdAsc(zone.getTenantId(), PURPOSE, List.of(zone.getId()))
        .stream().filter(route -> key(zone).equals(route.getRouteKey())).toList();
    save(zone, existing, PRIMARY, zone.getPrimaryDataSourceId(), 0);
    save(zone, existing, BACKUP, zone.getBackupDataSourceId(), 1);
  }

  void remove(Zone zone) {
    routes.deleteAll(routes.findByTenantIdAndPurposeAndZoneIdInOrderByIdAsc(zone.getTenantId(), PURPOSE, List.of(zone.getId()))
        .stream().filter(route -> key(zone).equals(route.getRouteKey())).toList());
  }

  private void save(Zone zone, List<DataSourceRoute> existing, String role, Long source, int priority) {
    DataSourceRoute route = existing.stream().filter(entry -> role.equals(entry.getRole())).findFirst().orElse(null);
    if (source == null) {
      if (route != null) routes.delete(route);
      return;
    }
    if (route == null) {
      route = new DataSourceRoute();
      route.setTenantId(zone.getTenantId());
      route.setZoneId(zone.getId());
      route.setRouteKey(key(zone));
      route.setPurpose(PURPOSE);
      route.setRole(role);
      route.setPriority(priority);
    } else if (!Objects.equals(route.getDataSourceId(), source)) {
      route.setHealthStatus("UNKNOWN");
      route.setLastTestedAt(null);
      route.setLastSuccessAt(null);
      route.setLastError(null);
      route.setLatencyMs(null);
      route.setConsecutiveFailures(0);
    }
    route.setDataSourceId(source);
    route.setGameId(zone.getGameId());
    route.setEnvironmentId(zone.getEnvironmentId());
    route.setUpdatedAt(Instant.now());
    routes.save(route);
  }

  private static String key(Zone zone) {
    return key(zone.getId());
  }

  private static String key(Long zoneId) {
    return "zone-server-binding:" + zoneId;
  }

  static boolean canonical(DataSourceRoute route) {
    return PURPOSE.equals(route.getPurpose()) && route.getZoneId() != null && key(route.getZoneId()).equals(route.getRouteKey());
  }
}
