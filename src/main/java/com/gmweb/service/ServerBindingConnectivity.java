package com.gmweb.service;

import com.gmweb.security.AuthorizationService;
import com.gmweb.web.OperationConflictException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/** Verifies changed binding targets before applying a zone configuration. */
@Service
public class ServerBindingConnectivity {
  private final ServerStatusService servers;
  private final DataSourceExecutionService sources;
  private final DynamicApiExecutionService apis;
  private final AuthorizationService authorization;
  private final AuditService audit;

  public record Request(Long version, Map<String, Object> proposed) {}
  public record Check(String binding, boolean reachable) {}
  public record Report(long version, List<Check> checks) {}

  public ServerBindingConnectivity(ServerStatusService servers, DataSourceExecutionService sources,
      DynamicApiExecutionService apis, AuthorizationService authorization, AuditService audit) {
    this.servers = servers;
    this.sources = sources;
    this.apis = apis;
    this.authorization = authorization;
    this.audit = audit;
  }

  public Report check(long zoneId, Request request, Authentication actor) {
    if (request == null || request.version() == null || request.proposed() == null)
      throw new IllegalArgumentException("请先预览区服改绑");
    requireCurrent(zoneId, request.version(), actor);
    var plan = servers.bindingPlan(zoneId, request.proposed());
    if (plan.version() != request.version()) throw changed();
    var current = plan.current();
    var proposed = plan.proposed();
    List<Check> checks = new ArrayList<>();
    checkDataSource(checks, "primaryDataSourceId", current.primaryDataSourceId(), proposed.primaryDataSourceId());
    checkDataSource(checks, "backupDataSourceId", current.backupDataSourceId(), proposed.backupDataSourceId());
    checkApi(checks, "primaryApiBindingId", current.primaryApiBindingId(), proposed.primaryApiBindingId(), zoneId);
    checkApi(checks, "backupApiBindingId", current.backupApiBindingId(), proposed.backupApiBindingId(), zoneId);
    requireCurrent(zoneId, request.version(), actor);
    audit.record(actor.getName(), "SERVER_PROPOSED_BINDINGS_CHECKED", String.valueOf(zoneId), "checks=" + checks);
    return new Report(plan.version(), List.copyOf(checks));
  }

  private void checkDataSource(List<Check> checks, String binding, Long current, Long next) {
    if (next == null || Objects.equals(next, current)) return;
    boolean reachable;
    try {
      reachable = sources.probeServerBinding(next);
    } catch (IllegalArgumentException unavailable) {
      reachable = false;
    }
    checks.add(new Check(binding, reachable));
  }

  private void checkApi(List<Check> checks, String binding, Long current, Long next, long zoneId) {
    if (next == null || Objects.equals(next, current)) return;
    DynamicApiExecutionService.PreparedRead read;
    try {
      read = apis.prepareZoneProbe(next);
    } catch (IllegalArgumentException unavailable) {
      checks.add(new Check(binding, false));
      return;
    }
    boolean reachable;
    try {
      var result = read.read(Map.of("zoneId", Long.toString(zoneId))).block(Duration.ofSeconds(5));
      reachable = ServerStatusProbe.result(result, zoneId) != null;
    } catch (RuntimeException failure) {
      reachable = false;
    }
    try {
      if (!read.stamp().equals(apis.prepareZoneProbe(next).stamp())) throw changed();
    } catch (IllegalArgumentException removed) {
      throw changed();
    }
    checks.add(new Check(binding, reachable));
  }

  private void requireCurrent(long zoneId, long version, Authentication actor) {
    var zone = servers.get(zoneId);
    if (!authorization.hasResourcePermission(actor, "config:write", zone.getGameId(), zone.getEnvironmentId(), zoneId)
        || !authorization.hasResourcePermission(actor, "datasource:execute", zone.getGameId(), zone.getEnvironmentId(), zoneId))
      throw new AccessDeniedException("缺少此区服的连接测试权限");
    if (zone.getVersion() != version) throw changed();
  }

  private static OperationConflictException changed() {
    return new OperationConflictException("区服或拟绑定的探测 API 已变更，请重新预览");
  }
}
