package com.gmweb.service;

import com.gmweb.model.CommandDefinition;
import com.gmweb.model.OperationTask;
import com.gmweb.service.ServerStatusService.CommandOutcome;
import com.gmweb.web.OperationConflictException;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Applies a single approved status request. The status probe records the actual remote state. */
@Component
public class ZoneStatusCommandExecutor implements OperationExecutor {
  private final ServerStatusService servers;
  private final RemoteCommandExecutor remote;

  public ZoneStatusCommandExecutor(ServerStatusService servers, RemoteCommandExecutor remote) {
    this.servers = servers;
    this.remote = remote;
  }

  @Override public String kind() { return "ZONE_STATUS"; }

  @Override
  public ExecutionResult execute(CommandDefinition definition, Map<String, Object> payload, OperationTask task) {
    if (task.getCommandVersion() == null || !definition.isApprovalRequired())
      throw new IllegalArgumentException("区服状态命令缺少审批版本");
    final long zoneId;
    try { zoneId = servers.reserveStatusCommand(definition.getCommandKey(), payload, task.getId(), task.getOperatorName()); }
    catch (OperationConflictException changed) { throw new IllegalArgumentException(changed.getMessage()); }
    ExecutionResult result;
    try {
      result = remote.execute(definition, payload, task);
    } catch (IllegalArgumentException rejected) {
      servers.recordStatusCommand(zoneId, task.getId(), null, CommandOutcome.REJECTED, task.getOperatorName());
      throw rejected;
    } catch (RuntimeException unknown) {
      servers.recordStatusCommand(zoneId, task.getId(), null, CommandOutcome.UNKNOWN, task.getOperatorName());
      throw unknown;
    }
    servers.recordStatusCommand(zoneId, task.getId(), (String) payload.get("status"),
        result.succeeded() == 1 ? CommandOutcome.ACCEPTED : CommandOutcome.REJECTED, task.getOperatorName());
    return result;
  }
}
