package com.gmweb.queryexecution.approval.query;

import com.gmweb.queryexecution.approval.ApprovalReason;
import com.gmweb.queryexecution.approval.ApprovalSummary;
import com.gmweb.queryexecution.approval.ApprovalSummaryCodec;
import com.gmweb.queryexecution.approval.FieldExportProfile;
import com.gmweb.queryexecution.approval.ScopeCategory;
import java.util.List;

/**
 * 摘要列的只读投影（R3 §2.4.2 {@code summary}）。
 *
 * <p>字段与 {@code approval-summary-v1} 同名同义；不含过滤值/字段值/连接串/凭据/规范字节/指纹。
 * 只从列值解码得到，不映射回 {@link ApprovalSummary}，也不参与指纹/CAS/授权。
 */
public record ApprovalSummaryView(
    String schema,
    Estimate estimate,
    List<ApprovalReason> reasons,
    FieldExportProfile fieldProfile,
    ScopeCategory scopeCategory,
    boolean formatExecutable) {

  public ApprovalSummaryView {
    reasons = List.copyOf(reasons);
  }

  /** 两轴规模投影，直接复用受理时冻结的 {@link ApprovalSummary.EstimateSize} 值。 */
  public record Estimate(ApprovalSummary.EstimateSize rows, ApprovalSummary.EstimateSize bytes) {}

  public static ApprovalSummaryView of(ApprovalSummary summary) {
    return new ApprovalSummaryView(
        ApprovalSummaryCodec.SCHEMA,
        new Estimate(summary.estimateRows(), summary.estimateBytes()),
        summary.reasons(),
        summary.fieldProfile(),
        summary.scopeCategory(),
        summary.formatExecutable());
  }
}
