package com.gmweb.service;

import com.gmweb.model.Zone;
import com.gmweb.security.AuthorizationService;
import com.gmweb.web.OperationConflictException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/** Reads the configured zone-specific API and records its response against the same zone version. */
@Service
public class ServerStatusProbe {
  private static final Set<String> STATUSES = Set.of("ONLINE", "MAINTENANCE", "OFFLINE");
  private final ServerStatusService servers;
  private final DynamicApiExecutionService api;
  private final AuthorizationService authorization;

  public ServerStatusProbe(ServerStatusService servers, DynamicApiExecutionService api,
      AuthorizationService authorization) {
    this.servers = servers;
    this.api = api;
    this.authorization = authorization;
  }

  public Map<String, Object> check(long id, Authentication actor) {
    Zone zone = servers.get(id);
    requireRead(zone, actor);
    Result result = probe(zone);
    requireRead(zone, actor);
    try {
      return servers.recordProbe(id, zone.getVersion(), result, actor.getName());
    } catch (org.springframework.dao.OptimisticLockingFailureException changed) {
      throw new OperationConflictException("区服配置已变更，请重新探测");
    }
  }

  void requireCurrentLogin(Zone zone, boolean expected, Authentication actor) {
    requireRead(zone, actor);
    Result result = probe(zone);
    requireRead(zone, actor);
    if (!Boolean.valueOf(expected).equals(result.loginOpen()))
      throw new OperationConflictException("游戏登录状态已变更或无法读取，请重新探测并申请");
  }

  private void requireRead(Zone zone, Authentication actor) {
    if (!authorization.hasResourcePermission(actor, "datasource:execute", zone.getGameId(), zone.getEnvironmentId(), zone.getId()))
      throw new AccessDeniedException("缺少此区服的探测权限");
  }

  private Result probe(Zone zone) {
    if (zone.getPrimaryApiBindingId() == null && zone.getBackupApiBindingId() == null)
      return new Result("UNKNOWN", null, null, null);
    Result primary = read(zone.getPrimaryApiBindingId(), zone.getId());
    if (primary != null) return primary;
    Result backup = read(zone.getBackupApiBindingId(), zone.getId());
    return backup == null ? new Result("UNHEALTHY", null, null, null) : backup;
  }

  private Result read(Long bindingId, long zoneId) {
    if (bindingId == null) return null;
    DynamicApiExecutionService.PreparedRead probe;
    try {
      probe = api.prepareZoneProbe(bindingId);
    } catch (RuntimeException unavailable) {
      return null;
    }
    Result fetched;
    try {
      fetched = result(probe.read(Map.of("zoneId", Long.toString(zoneId))).block(Duration.ofSeconds(5)), zoneId);
    } catch (RuntimeException failure) {
      fetched = null;
    }
    String current;
    try {
      current = api.prepareZoneProbe(bindingId).stamp();
    } catch (IllegalArgumentException removed) {
      current = null;
    }
    if (!probe.stamp().equals(current))
      throw new OperationConflictException("区服探测 API 已变更，请重新探测");
    return fetched;
  }

  static Result result(Map<?, ?> response, long zoneId) {
    if (response == null || !(response.get("status") instanceof String state) || !STATUSES.contains(state)
        || number(response.get("zoneId")) != zoneId) return null;
    Object count = response.get("onlineCount");
    long online = count == null ? 0 : number(count);
    if (online < 0 || online > 100_000_000) return null;
    Boolean loginOpen = response.get("loginOpen") instanceof Boolean open ? open : null;
    return new Result("HEALTHY", state, count == null ? null : (int) online, loginOpen);
  }

  private static long number(Object value) {
    if (!(value instanceof Number) && !(value instanceof String)) return -1;
    try { return new BigDecimal(value.toString()).longValueExact(); }
    catch (ArithmeticException | NumberFormatException invalid) { return -1; }
  }

  record Result(String health, String observed, Integer onlineCount, Boolean loginOpen) {}
}
