package com.gmweb.service;

import com.gmweb.model.CommandDefinition;
import com.gmweb.model.OperationTask;
import com.gmweb.model.Zone;
import com.gmweb.service.ServerStatusService.CommandOutcome;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** Applies an approved conditional change to the game login gate for one zone. */
@Component
public class ZoneLoginCommand implements OperationExecutor {
  static final String KIND = "ZONE_LOGIN";
  private final ServerStatusService servers;
  private final ServerStatusProbe probe;
  private final RemoteCommandExecutor remote;
  private final ScopeContextService scopes;
  private final CommandTaskAccess access;

  public ZoneLoginCommand(ServerStatusService servers, ServerStatusProbe probe, RemoteCommandExecutor remote,
      ScopeContextService scopes, CommandTaskAccess access) {
    this.servers = servers;
    this.probe = probe;
    this.remote = remote;
    this.scopes = scopes;
    this.access = access;
  }

  @Override public String kind() { return KIND; }

  static Map<String, Object> inputSchema() {
    return Map.of("type", "object", "additionalProperties", false,
        "required", List.of("zoneId", "zoneVersion", "expectedLoginOpen", "loginOpen", "reason"),
        "properties", Map.of(
            "zoneId", Map.of("type", "integer", "minimum", 1),
            "zoneVersion", Map.of("type", "integer", "minimum", 0),
            "expectedLoginOpen", Map.of("type", "boolean"),
            "loginOpen", Map.of("type", "boolean"),
            "reason", Map.of("type", "string", "minLength", 1, "maxLength", 500)));
  }

  @Override
  public ExecutionResult execute(CommandDefinition definition, Map<String, Object> payload, OperationTask task) {
    if (task.getCommandVersion() == null || task.getTenantId() == null || task.getZoneId() == null
        || task.getGameId() == null || task.getEnvironmentId() == null || task.getTotalItems() != 1
        || !definition.isApprovalRequired())
      throw new IllegalArgumentException("区服登录命令缺少有效的审批目标");
    requireDispatch(task);
    String key = definition.getCommandKey();
    Boolean requested = (Boolean) payload.get("loginOpen");
    try {
      Zone zone = servers.loginTarget(key, payload);
      if (!Objects.equals(zone.getId(), task.getZoneId()) || !Objects.equals(zone.getGameId(), task.getGameId())
          || !Objects.equals(zone.getEnvironmentId(), task.getEnvironmentId()))
        throw new IllegalArgumentException("区服登录命令目标与审批记录不一致");
      probe.requireCurrentLogin(zone, (Boolean) payload.get("expectedLoginOpen"),
          SecurityContextHolder.getContext().getAuthentication());
      requireDispatch(task);
      servers.reserveLoginCommand(key, payload, task.getId(), task.getOperatorName());
    } catch (OperationConflictException changed) {
      throw new IllegalArgumentException(changed.getMessage());
    }
    ExecutionResult result;
    try {
      requireDispatch(task);
      result = remote.execute(definition, payload, task,
          (receipt, succeeded) -> matches(task, requested, receipt, succeeded));
    } catch (IllegalArgumentException | AccessDeniedException rejected) {
      record(task, requested, CommandOutcome.REJECTED);
      throw rejected;
    } catch (RuntimeException uncertain) {
      record(task, requested, CommandOutcome.UNKNOWN);
      throw uncertain;
    }
    record(task, requested, result.succeeded() == 1 ? CommandOutcome.ACCEPTED : CommandOutcome.REJECTED);
    return result;
  }

  private void requireDispatch(OperationTask task) {
    access.require(task, "config:release");
    access.require(task, "command:submit");
    if (!scopes.loadTenant(task.getTenantId()).acceptsWrites())
      throw new IllegalArgumentException("租户已暂停写入，请核对后重新提交");
    if (task.getLeaseUntil() == null || !task.getLeaseUntil().isAfter(Instant.now()))
      throw new IllegalArgumentException("区服登录命令执行许可已过期");
  }

  private void record(OperationTask task, boolean requested, CommandOutcome outcome) {
    servers.recordLoginCommand(task.getZoneId(), task.getId(), requested, outcome, task.getOperatorName());
  }

  static boolean matches(OperationTask task, boolean requested, Map<?, ?> receipt, int succeeded) {
    if (!task.getOperationId().equals(receipt.get("operationId"))
        || !task.getTenantId().toString().equals(Objects.toString(receipt.get("tenantId"), ""))
        || !task.getZoneId().toString().equals(Objects.toString(receipt.get("zoneId"), ""))
        || !task.getGameId().toString().equals(Objects.toString(receipt.get("gameId"), ""))
        || !task.getEnvironmentId().toString().equals(Objects.toString(receipt.get("environmentId"), ""))) return false;
    if (succeeded == 0) return "REJECTED".equals(receipt.get("outcome"));
    return "APPLIED".equals(receipt.get("outcome")) && Boolean.valueOf(requested).equals(receipt.get("loginOpen"))
        && Boolean.valueOf(!requested).equals(receipt.get("previousLoginOpen"));
  }
}
