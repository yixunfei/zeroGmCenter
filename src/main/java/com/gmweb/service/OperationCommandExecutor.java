package com.gmweb.service;

import com.gmweb.model.CommandDefinition;
import com.gmweb.model.OperationTask;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Executor for {@code OPERATION} commands. It delegates to the existing operation
 * service, which is how mail, announcement, redeem-code, region and data-mutation
 * operations migrate onto Command Definition without duplicating their business rules
 * (roadmap 4.4 / CMD-001).
 */
@Component
public class OperationCommandExecutor implements OperationExecutor {
  private final OperationsService operations;

  public OperationCommandExecutor(OperationsService operations) {
    this.operations = operations;
  }

  @Override
  public String kind() {
    return "OPERATION";
  }

  @Override
  public ExecutionResult execute(CommandDefinition definition, Map<String, Object> payload, OperationTask task) {
    String reference = definition.getExecutorRef() == null ? "" : definition.getExecutorRef().trim();
    if (reference.isBlank()) throw new IllegalArgumentException("Operation executor requires an operation kind");
    Map<String, Object> body = new java.util.LinkedHashMap<>(payload);
    body.put("confirm", true);
    String idempotencyKey = "task:" + task.getId();
    OperationResult result;
    if ("data-mutations".equals(reference)) {
      result = operations.mutate(body, idempotencyKey, task.getOperatorName());
    } else {
      result = operations.create(reference, body, idempotencyKey, task.getOperatorName());
    }
    int succeeded = Math.max(1, task.getTargetCount() > 0 ? task.getTargetCount() : result.targetCount());
    return new ExecutionResult(succeeded, 0, result.message());
  }
}
