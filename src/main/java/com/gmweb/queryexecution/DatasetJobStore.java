package com.gmweb.queryexecution;

import com.gmweb.service.DailyExportQuota;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Short platform transactions only. Lease tokens fence all progress and publication writes. */
@Service
public class DatasetJobStore {
  private final DatasetJobRepository jobs;
  private final DailyExportQuota quotas;
  private final ExecutionLimits limits;
  private final ExportClaimApprovalGate gate;

  public DatasetJobStore(
      DatasetJobRepository jobs,
      DailyExportQuota quotas,
      ExecutionLimits limits,
      ExportClaimApprovalGate gate) {
    this.jobs = jobs;
    this.quotas = quotas;
    this.limits = limits;
    this.gate = gate;
  }

  /**
   * G-2 锁内领取（R5 §5.4 唯一顺序）：先判执行轴——拒绝未过期 RUNNING 与终态复活；RUNNING
   * 租约过期走独立恢复分支（refund 旧 quotaDay → attempts 阈值 → 新 token/租约/UTC 日），
   * 不复审审批轴/有效期/规则/strict，冻结事实不动。QUEUED 行先过锁内审批门
   * （A4/strict 失败终态在门内同事务完成），再沿用 attempts 检查与原首次领取协议。
   */
  @Transactional
  public DatasetJob claim(long id) {
    DatasetJob job = jobs.lock(id).orElseThrow();
    Instant now = Instant.now();
    if ("RUNNING".equals(job.getStatus())) {
      if (job.getLeaseUntil() == null || !job.getLeaseUntil().isBefore(now)) return null;
      refund(job);
      if (job.getAttempts() >= 3) {
        finish(job, "FAILED", "任务恢复次数超过上限，请重新创建");
        return null;
      }
      return start(job, now);
    }
    if (!"QUEUED".equals(job.getStatus())) return null;
    if (!gate.admitsFirstClaim(job)) return null;
    if (job.getAttempts() >= 3) {
      finish(job, "FAILED", "任务恢复次数超过上限，请重新创建");
      return null;
    }
    return start(job, now);
  }

  private DatasetJob start(DatasetJob job, Instant now) {
    job.setStatus("RUNNING");
    job.setLeaseToken(UUID.randomUUID().toString());
    job.setLeaseUntil(now.plusSeconds(120));
    job.setAttempts(job.getAttempts() + 1);
    job.setStartedAt(now);
    job.setFinishedAt(null);
    job.setRowCount(0);
    job.setByteCount(0);
    job.setQuotaDay(LocalDate.now(ZoneOffset.UTC).toString());
    job.setQuotaTracked(true);
    return jobs.saveAndFlush(job);
  }

  @Transactional
  public void renew(long id, String token) {
    running(id, token).setLeaseUntil(Instant.now().plusSeconds(120));
  }

  @Transactional
  public void progress(long id, String token, long rows, long bytes) {
    DatasetJob job = running(id, token);
    // X8（设计 R2 §7.2）：历史行可能没有冻结记账日。null 日不得转成今天/空串/默认日，也不得
    // 交给 SQL 去撞 usage_day 非空约束；在任何账本写入与任务行计数更新之前以普通异常失败关闭。
    if (job.getQuotaDay() == null)
      throw new IllegalStateException("任务缺少冻结记账日，无法记账导出用量");
    // 第二道防线消费任务行冻结列（R5 §4.3）：当前配置不参与在途/恢复校验。
    FrozenExportBudget budget = FrozenExportBudget.of(job);
    long delta = rows - job.getRowCount();
    if (delta < 0 || rows > budget.rows() || bytes > budget.bytes())
      throw new IllegalArgumentException("导出超过行数或文件大小预算，请缩小查询范围");
    quotas.reserve(job.getTenantId(), job.getQuotaDay(), delta);
    job.setRowCount(rows);
    job.setByteCount(bytes);
    job.setLeaseUntil(Instant.now().plusSeconds(120));
  }

  @Transactional
  public boolean succeed(long id, String token, String artifact, String consistency) {
    DatasetJob job = running(id, token);
    job.setArtifactKey(artifact);
    job.setConsistency(consistency);
    job.setExpiresAt(Instant.now().plusSeconds(limits.retentionSeconds()));
    finish(job, "SUCCEEDED", null);
    return true;
  }

  @Transactional
  public boolean fail(long id, String token, String message) {
    DatasetJob job = jobs.lock(id).orElseThrow();
    if (!"RUNNING".equals(job.getStatus()) || !Objects.equals(token, job.getLeaseToken())) return false;
    refund(job);
    finish(job, "FAILED", message);
    return true;
  }

  @Transactional
  public void cancel(long id, long tenant, String actor) {
    DatasetJob job = jobs.lock(id).orElseThrow();
    if (!job.getTenantId().equals(tenant) || !job.getOwner().equals(actor))
      throw new org.springframework.security.access.AccessDeniedException("无权取消此任务");
    if (!List.of("QUEUED", "RUNNING").contains(job.getStatus())) return;
    refund(job);
    finish(job, "CANCELLED", "由用户取消");
  }

  @Transactional
  public void expire(long id) {
    DatasetJob job = jobs.lock(id).orElseThrow();
    if ("SUCCEEDED".equals(job.getStatus()) && job.getExpiresAt().isBefore(Instant.now()))
      job.setStatus("EXPIRED");
  }

  private DatasetJob running(long id, String token) {
    DatasetJob job = jobs.lock(id).orElseThrow();
    if (!"RUNNING".equals(job.getStatus())
        || !Objects.equals(token, job.getLeaseToken())
        || job.getLeaseUntil().isBefore(Instant.now()))
      throw new IllegalStateException("任务已取消或执行租约失效");
    return job;
  }

  private void refund(DatasetJob job) {
    if (job.getRowCount() == 0 || job.getQuotaDay() == null) return;
    quotas.release(job.getTenantId(), job.getQuotaDay(), job.getRowCount());
    job.setRowCount(0);
    job.setByteCount(0);
  }

  private void finish(DatasetJob job, String status, String failure) {
    job.setStatus(status);
    job.setFailure(failure);
    job.setFinishedAt(Instant.now());
    job.setLeaseToken(null);
    job.setLeaseUntil(null);
  }
}
