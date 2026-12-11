package com.gmweb.queryexecution.approval.query;

import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.security.ApprovalValueScopeReason;
import java.time.Instant;
import java.util.List;

/**
 * 审批视图（R3 §2.4.2 {@code approval}）：只读展示，不参与授权、CAS、预算、claim。
 *
 * <p>{@code tenantId} 只回显当前已认证租户（行由 tenant-scoped 查询取得），不是查询谓词。
 * {@code valueScopeReason} 仅在 {@code valuesVisible=false} 时给出受控原因。
 */
public record ApprovalDetailView(
    ApprovalState state,
    long tenantId,
    String policyStamp,
    String requestKey,
    String fingerprint,
    String rulesVersion,
    String format,
    Boolean formatExecutable,
    FormatExecutableSource formatExecutableSource,
    Long allowedMaxRows,
    Long allowedMaxBytes,
    Instant pendingExpiresAt,
    boolean pendingExpired,
    boolean decidable,
    boolean factsComplete,
    List<FactsWarning> factsWarnings,
    boolean valuesVisible,
    ValueScope valueScope,
    ApprovalValueScopeReason valueScopeReason,
    String decidedBy,
    Instant decidedAt,
    Instant approvalValidUntil,
    SummaryStatus summaryStatus,
    ApprovalSummaryView summary,
    FrozenQueryView query) {

  public ApprovalDetailView {
    factsWarnings = List.copyOf(factsWarnings);
  }

  /** 值范围展示类别：{@code NONE} 表示本次响应不含过滤值原文。 */
  public enum ValueScope {
    TENANT,
    GAME,
    ENVIRONMENT,
    ZONE,
    NONE
  }

  /** {@code formatExecutable} 的来源：摘要快照 / 当前能力注解 / 无法给出。 */
  public enum FormatExecutableSource {
    SUMMARY,
    CAPABILITY,
    UNKNOWN
  }
}
