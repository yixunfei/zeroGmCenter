package com.gmweb.service;

import com.gmweb.model.ExportJob;
import com.gmweb.model.OperationTask;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.security.BackgroundExecutionContext;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Executes queued commands and export jobs off the web request thread (roadmap 4.4/4.9, CMD-002 and
 * OPS-001).
 *
 * <p>Each task is claimed under a lease in the database, so running several application instances
 * cannot double-execute the same command. A task whose lease expired while RUNNING is recovered
 * rather than left stuck, which is what makes a worker crash safe.
 */
@Component
public class CommandWorker {
  private static final Logger log = LoggerFactory.getLogger(CommandWorker.class);
  private static final int MAX_ITERATIONS = 200;

  private final OperationTaskRepository tasks;
  private final ExportJobRepository exports;
  private final CommandEngineService commands;
  private final CommandTaskTransitions transitions;
  private final ExportJobService exportJobs;
  private final MetricsService metrics;
  private final String workerId = "command-" + UUID.randomUUID();
  private final long leaseSeconds;

  public CommandWorker(
      OperationTaskRepository tasks,
      ExportJobRepository exports,
      CommandEngineService commands,
      CommandTaskTransitions transitions,
      ExportJobService exportJobs,
      MetricsService metrics,
      @org.springframework.beans.factory.annotation.Value(
              "${app.platform.worker.lease-seconds:120}")
          long leaseSeconds) {
    this.tasks = tasks;
    this.exports = exports;
    this.commands = commands;
    this.transitions = transitions;
    this.exportJobs = exportJobs;
    this.metrics = metrics;
    this.leaseSeconds = leaseSeconds;
  }

  @Scheduled(fixedDelayString = "${app.platform.worker.fixed-delay-ms:2000}")
  public void poll() {
    processOnce();
  }

  /** Deterministic drain hook for tests and operators; no sleeps or polling required. */
  public int processOnce() {
    int processed = 0;
    processed += recoverExpired();
    for (OperationTask task : tasks.findDispatchable(Instant.now())) {
      if (processed >= MAX_ITERATIONS) break;
      if (tasks.claim(
              task.getId(), workerId, Instant.now().plusSeconds(leaseSeconds), Instant.now())
          != 1) continue;
      try (var context =
          new BackgroundExecutionContext(
              task.getTenantId(),
              task.getGameId(),
              task.getEnvironmentId(),
              task.getZoneId(),
              task.getOperatorName())) {
        if (executeCommand(task)) processed++;
      }
    }
    for (ExportJob job : exports.findByStatus(ExportJob.PENDING)) {
      if (processed >= MAX_ITERATIONS) break;
      try (var context =
          new BackgroundExecutionContext(job.getTenantId(), null, null, job.getRequestedBy())) {
        exportJobs.run(job.getId());
        processed++;
      } catch (RuntimeException e) {
        log.warn("Export job {} failed to run: {}", job.getId(), e.getClass().getSimpleName());
      }
    }
    return processed;
  }

  private boolean executeCommand(OperationTask task) {
    try {
      commands.execute(task.getId(), workerId);
      return true;
    } catch (RuntimeException e) {
      log.warn("Command task {} failed to execute: {}", task.getId(), e.getClass().getSimpleName());
      // An uncommitted outcome stays leased and will be recovered to manual review.
      return false;
    }
  }

  /** Flags expired executions for review because their remote outcome is unknown. */
  public int recoverExpired() {
    List<OperationTask> expired = tasks.findExpiredLeases(Instant.now());
    int recovered = 0;
    for (OperationTask task : expired) {
      try (var context =
          new BackgroundExecutionContext(
              task.getTenantId(),
              task.getGameId(),
              task.getEnvironmentId(),
              task.getZoneId(),
              task.getOperatorName())) {
        if (transitions.recover(task)) {
          recovered++;
          metrics.increment("worker.tasks.recovered");
        }
      } catch (RuntimeException e) {
        log.warn(
            "Expired lease for task {} could not be recovered: {}",
            task.getId(),
            e.getClass().getSimpleName());
      }
    }
    return recovered;
  }
}
