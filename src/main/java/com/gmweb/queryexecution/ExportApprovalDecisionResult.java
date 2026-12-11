package com.gmweb.queryexecution;

import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.queryexecution.approval.query.FactsCompleteness;
import java.time.Instant;

/**
 * 审批裁决内核的输出结果（R5 §5.5 唯一有序算法；R3 §6.2 事务内展示投影）。
 *
 * <p>行态相关结论以受控结果返回（含幂等 200 语义）；权限缺失（403）、指纹缺省/格式错（422）
 * 与 P-3 未配置（内核不可用）在触行前以异常表达，由调用边界映射为对应语义。
 * 结果只暴露受控事实：执行状态、审批状态、首次审批人/时间/有效期，以及同一事务行内的
 * 完整指纹、规则版本、格式、预算与五列完整性投影。失败 outcome 的展示投影一律为 null，
 * 避免 HTTP 失败响应泄露行内事实。本记录不含过滤原文、owner 或 spec。
 */
public record ExportApprovalDecisionResult(
    Outcome outcome,
    String status,
    ApprovalState approvalState,
    String approvedBy,
    Instant approvedAt,
    Instant approvalValidUntil,
    String approvalFingerprint,
    String approvalRulesVersion,
    String format,
    Long allowedMaxRows,
    Long allowedMaxBytes,
    FactsCompleteness facts) {

  /** 对应 API 的响应语义码；本记录不负责 HTTP 序列化。 */
  public int httpSemantic() {
    return switch (outcome) {
      case APPROVED, REJECTED, ALREADY_DECIDED -> 200;
      case NOT_FOUND -> 404;
      case SELF_APPROVAL_FORBIDDEN -> 403;
      case FINGERPRINT_MISMATCH, OPPOSITE_DECISION, NOT_QUEUED, PENDING_EXPIRED -> 409;
    };
  }

  public boolean decided() {
    return outcome == Outcome.APPROVED || outcome == Outcome.REJECTED;
  }

  /** 首次裁决（APPROVED/REJECTED）为 true；同向重试与所有失败 outcome 为 false。 */
  public boolean firstDecision() {
    return decided();
  }

  public enum Outcome {
    /** G-1 成功：本事务首次批准。 */
    APPROVED,
    /** G-1R 成功：本事务首次拒绝。 */
    REJECTED,
    /** 同向重试幂等 200：保留首次事实，不改列、不新增审计。 */
    ALREADY_DECIDED,
    /** 不存在或跨租户 404，不泄露存在性。 */
    NOT_FOUND,
    /** owner==actor 自审资格 403，先于状态/幂等。 */
    SELF_APPROVAL_FORBIDDEN,
    /** 指纹与行内冻结指纹不符 409，先于同方向重试。 */
    FINGERPRINT_MISMATCH,
    /** 已达相反裁决 409。 */
    OPPOSITE_DECISION,
    /** 尚未裁决且执行轴非 QUEUED（迟到首次裁决）409。 */
    NOT_QUEUED,
    /** QUEUED+PENDING 且非 NULL 截止不晚于 DB now（等待 A5 终态化）409。 */
    PENDING_EXPIRED
  }
}
