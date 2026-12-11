package com.gmweb.service;

import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Resolves a command executor by kind. Unknown kinds are rejected at definition time. */
@Service
public class OperationExecutorRegistry {
  private final Map<String, OperationExecutor> executors = new HashMap<>();

  public OperationExecutorRegistry(List<OperationExecutor> discovered) {
    for (OperationExecutor executor : discovered) {
      executors.put(executor.kind().toUpperCase(Locale.ROOT), executor);
    }
  }

  public boolean supports(String kind) {
    return kind != null && executors.containsKey(kind.toUpperCase(Locale.ROOT));
  }

  public OperationExecutor require(String kind) {
    OperationExecutor executor = kind == null ? null : executors.get(kind.toUpperCase(Locale.ROOT));
    if (executor == null) throw new IllegalArgumentException("Command executor is not registered: " + kind);
    return executor;
  }

  public java.util.Set<String> kinds() {
    return java.util.Collections.unmodifiableSet(executors.keySet());
  }
}
