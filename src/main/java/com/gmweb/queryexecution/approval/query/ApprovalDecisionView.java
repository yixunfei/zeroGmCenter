package com.gmweb.queryexecution.approval.query;

import com.gmweb.queryexecution.ExportApprovalDecisionResult;
import com.gmweb.queryexecution.approval.ApprovalState;
import java.time.Instant;
import java.util.List;

/**
 * 裁决 200 响应视图（R3 §2.4.1）。
 *
 * <p>只从内核同一事务行返回的 {@link ExportApprovalDecisionResult} 装配；不反射请求指纹、
 * 不使用审计前缀、不在事务后重读。{@code firstDecision} 仅在首次 APPROVED/REJECTED 为 true；
 * 同向重试保留首次裁决人/时间/有效期。{@code factsComplete}/{@code factsWarnings} 只是五列
 * 缺失性提示，不是 HTTP 门禁。响应不返回 reason。
 *
 * <p>{@code format} 保留同一行存储的原始字符串：未知但非 null 的历史值照常返回，只有 SQL NULL
 * 才是 null，不把未知值伪装成列缺失。
 */
public record ApprovalDecisionView(
    long jobId,
    ExportApprovalDecisionResult.Outcome outcome,
    boolean firstDecision,
    String status,
    ApprovalState approvalState,
    String approvalFingerprint,
    String rulesVersion,
    String format,
    Long allowedMaxRows,
    Long allowedMaxBytes,
    String decidedBy,
    Instant decidedAt,
    Instant approvalValidUntil,
    boolean factsComplete,
    List<FactsWarning> factsWarnings) {

  public ApprovalDecisionView {
    factsWarnings = List.copyOf(factsWarnings);
  }

  public static ApprovalDecisionView of(long jobId, ExportApprovalDecisionResult result) {
    return new ApprovalDecisionView(
        jobId,
        result.outcome(),
        result.firstDecision(),
        result.status(),
        result.approvalState(),
        result.approvalFingerprint(),
        result.approvalRulesVersion(),
        result.format(),
        result.allowedMaxRows(),
        result.allowedMaxBytes(),
        result.approvedBy(),
        result.approvedAt(),
        result.approvalValidUntil(),
        result.facts().complete(),
        result.facts().warnings());
  }
}
