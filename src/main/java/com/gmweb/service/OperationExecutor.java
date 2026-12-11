package com.gmweb.service;

import com.gmweb.model.CommandDefinition;
import com.gmweb.model.OperationTask;

import java.util.Map;

/**
 * Executes a declarative command (roadmap 4.4). Implementations are registered by kind and
 * resolved through {@link OperationExecutorRegistry}.
 */
public interface OperationExecutor {
  String kind();

  ExecutionResult execute(CommandDefinition definition, Map<String, Object> payload, OperationTask task);

  record ExecutionResult(int succeeded, int failed, String message) {}
}
