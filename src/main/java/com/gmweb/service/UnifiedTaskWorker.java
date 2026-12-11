package com.gmweb.service;

import com.gmweb.model.OperationTask;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.security.BackgroundExecutionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reconciles the command queue with durable tasks (roadmap 4.4/4.9).
 *
 * <p>Some commands are submitted through the legacy operations API while others come from
 * Command Definition. Both are represented as OperationTask rows; this worker gives both
 * routes the same lease, retry, dead-letter and crash-recovery guarantees.
 */
@Component
public class UnifiedTaskWorker {
  private static final Logger log = LoggerFactory.getLogger(UnifiedTaskWorker.class);
  private final OperationTaskRepository tasks;
  private final CommandEngineService commands;
  private final MetricsService metrics;
  private final String workerId = "task-worker-" + UUID.randomUUID();
  private final long leaseSeconds;
  private final AtomicBoolean running = new AtomicBoolean(true);

  public UnifiedTaskWorker(OperationTaskRepository tasks, CommandEngineService commands, MetricsService metrics,
      @org.springframework.beans.factory.annotation.Value("${app.platform.worker.lease-seconds:120}") long leaseSeconds) {
    this.tasks = tasks;
    this.commands = commands;
    this.metrics = metrics;
    this.leaseSeconds = leaseSeconds;
  }

  @Scheduled(fixedDelayString = "${app.platform.worker.fixed-delay-ms:2000}")
  public void poll() {
    if (running.get()) drain(100);
  }

  public int drain(int limit) {
    int completed = 0;
    for (OperationTask task : tasks.findDispatchable(Instant.now())) {
      if (completed >= Math.max(1, limit)) break;
      if (task.getId() == null || !claim(task.getId())) continue;
      try (var context = new BackgroundExecutionContext(task.getTenantId(), task.getGameId(), task.getEnvironmentId(), task.getZoneId(), task.getOperatorName())) {
        OperationTask result = commands.execute(task.getId(), workerId);
        metrics.increment("worker.tasks.processed");
        if (OperationTask.FAILED.equals(result.getStatus()) && result.getAttemptCount() >= result.getMaxAttempts()) {
          metrics.increment("worker.tasks.dead_letter");
        }
        completed++;
      } catch (RuntimeException failure) {
        log.warn("Command task {} could not settle: {}", task.getId(), failure.getClass().getSimpleName());
      }
    }
    return completed;
  }

  private boolean claim(long id) {
    return tasks.claim(id, workerId, Instant.now().plusSeconds(leaseSeconds), Instant.now()) == 1;
  }

  public void pause() {
    running.set(false);
  }

  public void resume() {
    running.set(true);
  }
}
