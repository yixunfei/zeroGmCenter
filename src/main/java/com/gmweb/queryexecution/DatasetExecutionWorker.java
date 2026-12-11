package com.gmweb.queryexecution;

import com.gmweb.queryexecution.approval.ExportApprovalAdmissionRules;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Worker 仅做有限调度与逐行故障隔离。tick 只把 §9.3 候选（审批允许的 QUEUED 或过期
 * RUNNING 租约，数据库时钟谓词）送入领取——授权在 claim 行锁内重判，候选不是授权事实。
 * cleanup 复用 60s 骨架并追加 A5/A6 有限清扫（每轮 ≤200 行、单行失败不中止整轮、A6 跨轮
 * 轮转游标），保留既有产物到期与孤儿清理；不承诺所有任务 60s 内终态。
 */
@Component
@ConditionalOnProperty(
    name = "app.data-platform.worker.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class DatasetExecutionWorker {
  private final DatasetJobRepository jobs;
  private final DatasetScheduleRepository schedules;
  private final DatasetScheduleService scheduler;
  private final DatasetJobApprovalSql approvalCandidates;
  private final ExportApprovalAdmissionRules approvalRules;
  private final ExportApprovalPendingTimeoutService pendingTimeouts;
  private final ExportApprovalStaleCleanupService staleCleanups;
  private final DatasetJobRunner runner;
  private final DatasetJobStore store;
  private final ExportArtifacts artifacts;
  private final AtomicInteger active = new AtomicInteger();
  private final ExecutorService executor =
      Executors.newFixedThreadPool(
          2,
          task -> {
            Thread thread = new Thread(task, "dataset-export-worker");
            thread.setDaemon(true);
            return thread;
          });

  public DatasetExecutionWorker(
      DatasetJobRepository jobs,
      DatasetScheduleRepository schedules,
      DatasetScheduleService scheduler,
      DatasetJobApprovalSql approvalCandidates,
      ExportApprovalAdmissionRules approvalRules,
      ExportApprovalPendingTimeoutService pendingTimeouts,
      ExportApprovalStaleCleanupService staleCleanups,
      DatasetJobRunner runner,
      DatasetJobStore store,
      ExportArtifacts artifacts) {
    this.jobs = jobs;
    this.schedules = schedules;
    this.scheduler = scheduler;
    this.approvalCandidates = approvalCandidates;
    this.approvalRules = approvalRules;
    this.pendingTimeouts = pendingTimeouts;
    this.staleCleanups = staleCleanups;
    this.runner = runner;
    this.store = store;
    this.artifacts = artifacts;
  }

  @Scheduled(fixedDelay = 5000, initialDelay = 10000)
  public void tick() {
    for (var schedule :
        schedules.findByEnabledTrueAndNextRunAtLessThanEqualOrderByNextRunAtAsc(
            Instant.now(), PageRequest.of(0, 20))) {
      try {
        scheduler.dispatch(schedule.getId());
      } catch (RuntimeException ignored) {
        /* A rolled-back occurrence remains due for the next tick. */
      }
    }
    for (long id :
        approvalCandidates.claimableIds(approvalRules.config().rulesVersion(), 4)) {
      if (active.get() >= 2) break;
      active.incrementAndGet();
      try {
        executor.submit(
            () -> {
              try {
                runner.run(id);
              } finally {
                active.decrementAndGet();
              }
            });
      } catch (RejectedExecutionException stopping) {
        active.decrementAndGet();
        break;
      }
    }
  }

  @Scheduled(fixedDelay = 60000, initialDelay = 60000)
  public void cleanup() {
    for (var job :
        jobs.findByStatusAndExpiresAtBefore("SUCCEEDED", Instant.now(), PageRequest.of(0, 100))) {
      try {
        artifacts.delete(job.getArtifactKey());
        store.expire(job.getId());
      } catch (Exception ignored) {
        /* Retry without exposing filesystem details. */
      }
    }
    try {
      for (String key : artifacts.staleFiles(Instant.now().minusSeconds(7200)))
        if (!jobs.existsByArtifactKey(key)) artifacts.delete(key);
    } catch (Exception ignored) {
      /* Retry next sweep. */
    }
    try {
      pendingTimeouts.sweep();
    } catch (RuntimeException sweepFailure) {
      log("approval-pending-timeout-sweep-failed", sweepFailure);
    }
    try {
      staleCleanups.sweep();
    } catch (RuntimeException sweepFailure) {
      log("approval-stale-sweep-failed", sweepFailure);
    }
  }

  @PreDestroy
  public void shutdown() {
    runner.shutdown();
    executor.shutdownNow();
  }

  private static void log(String event, RuntimeException failure) {
    System.getLogger(DatasetExecutionWorker.class.getName())
        .log(System.Logger.Level.WARNING, "{0}（本轮跳过，下一轮重试）", event, failure);
  }
}
