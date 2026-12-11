package com.gmweb.service;

import java.math.BigDecimal;
import com.gmweb.model.CommandDefinition;
import com.gmweb.model.OperationTask;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiPredicate;

/**
 * Executor for {@code REMOTE} commands. The destination is resolved from a server-side
 * connector reference, never from the request, and an indeterminate outcome is reported as
 * unknown so the engine routes it to manual review instead of retrying a side effect.
 */
@Component
public class RemoteCommandExecutor implements OperationExecutor {
  private final ConnectorEndpointResolver endpoints;

  public RemoteCommandExecutor(ConnectorEndpointResolver endpoints) {
    this.endpoints = endpoints;
  }

  @Override
  public String kind() {
    return "REMOTE";
  }

  @Override
  public ExecutionResult execute(CommandDefinition definition, Map<String, Object> payload, OperationTask task) {
    return execute(definition, payload, task, (reply, succeeded) -> true);
  }

  ExecutionResult execute(CommandDefinition definition, Map<String, Object> payload, OperationTask task,
      BiPredicate<Map<?, ?>, Integer> receiptMatches) {
    long tenant = task.getTenantId() == null ? TenantContext.require() : task.getTenantId();
    ConnectorEndpointResolver.Endpoint endpoint = endpoints.resolveCommand(tenant, definition.getExecutorRef(),
        task.getCommandDestinationStamp());
    Map<String, Object> envelope = new LinkedHashMap<>();
    envelope.put("commandKey", definition.getCommandKey());
    envelope.put("taskId", task.getId());
    envelope.put("operationId", task.getOperationId());
    envelope.put("tenantId", tenant);
    envelope.put("gameId", task.getGameId());
    envelope.put("environmentId", task.getEnvironmentId());
    envelope.put("actor", task.getOperatorName());
    envelope.put("actorType", "OPERATOR");
    if (task.getZoneId() != null) envelope.put("zoneId", task.getZoneId());
    else if ("ZONE_STATUS".equals(definition.getExecutorKind())) envelope.put("zoneId", payload.get("zoneId"));
    envelope.put("payload", payload);
    String idempotencyKey = task.getIdempotencyKey() == null || task.getIdempotencyKey().isBlank()
        ? "task:" + task.getId() : task.getIdempotencyKey();
    Map<?, ?> response = endpoints.postCommand(endpoint, envelope, idempotencyKey, Map.class);
    return verifyReceipt(response, task.getTotalItems(), receiptMatches);
  }

  static ExecutionResult verifyReceipt(Map<?, ?> response, int totalItems, BiPredicate<Map<?, ?>, Integer> receiptMatches) {
    if (response == null) throw invalidReceipt();
    int succeeded = count(response.get("succeeded"));
    int failed = count(response.get("failed"));
    long reported = (long) succeeded + failed;
    if (reported != totalItems || !receiptMatches.test(response, succeeded)) throw invalidReceipt();
    return new ExecutionResult(succeeded, failed, "Remote command result received");
  }

  private static int count(Object value) {
    if (!(value instanceof Number) && !(value instanceof String)) throw invalidReceipt();
    try {
      int count = new BigDecimal(value.toString()).intValueExact();
      if (count >= 0) return count;
    } catch (ArithmeticException | NumberFormatException ignored) {
      // The response does not report an exact nonnegative item count.
    }
    throw invalidReceipt();
  }

  private static RemoteOutcomeUnknownException invalidReceipt() {
    return new RemoteOutcomeUnknownException("Remote command did not return a complete execution receipt");
  }
}
