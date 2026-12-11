package com.gmweb.queryexecution.approval.query;

import com.gmweb.queryexecution.DatasetJob;
import java.time.Instant;

/**
 * 任务详情视图（R3 §2.4.2）：现有 {@code JobView} 字段 + {@code gameId}/{@code owner}/
 * {@code questionVersion}，以及可空 {@code approval}（历史行或未进入审批链时为 null）。
 *
 * <p>只从任务行与已冻结列读取；不查 question、不重算指纹、不触发导出。
 */
public record JobDetailView(
    long id,
    long questionId,
    long questionVersion,
    String name,
    Long gameId,
    String owner,
    Long scheduleId,
    String status,
    int attempts,
    long rowCount,
    long byteCount,
    String failure,
    String consistency,
    Instant createdAt,
    Instant finishedAt,
    Instant expiresAt,
    ApprovalDetailView approval) {

  public static JobDetailView of(DatasetJob job, ApprovalDetailView approval) {
    return new JobDetailView(
        job.getId(),
        job.getQuestionId(),
        job.getQuestionVersion(),
        job.getName(),
        job.getGameId(),
        job.getOwner(),
        job.getScheduleId(),
        job.getStatus(),
        job.getAttempts(),
        job.getRowCount(),
        job.getByteCount(),
        job.getFailure(),
        job.getConsistency(),
        job.getCreatedAt(),
        job.getFinishedAt(),
        job.getExpiresAt(),
        approval);
  }
}
