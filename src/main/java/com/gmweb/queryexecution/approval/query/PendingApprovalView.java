package com.gmweb.queryexecution.approval.query;

import java.time.Instant;
import java.util.List;

/**
 * 待决列表项（R3 §2.4.3）：只有元数据、完整性提示与摘要。
 *
 * <p>刻意不含查询字段/过滤值/specJson 片段；{@code approvalFingerprint} 是完整 64 位行内指纹
 * （审计用的 12 位前缀不在此列）。{@code factsComplete=false} 与不可用摘要都不会阻止该行出现，
 * 也不表示不可裁决。
 */
public record PendingApprovalView(
    long id,
    String owner,
    long gameId,
    long questionId,
    String questionName,
    Long scheduleId,
    Instant createdAt,
    Instant pendingExpiresAt,
    boolean pendingExpired,
    String format,
    Long allowedMaxRows,
    Long allowedMaxBytes,
    String approvalFingerprint,
    String rulesVersion,
    boolean factsComplete,
    List<FactsWarning> factsWarnings,
    SummaryStatus summaryStatus,
    ApprovalSummaryView summary) {

  public PendingApprovalView {
    factsWarnings = List.copyOf(factsWarnings);
  }
}
