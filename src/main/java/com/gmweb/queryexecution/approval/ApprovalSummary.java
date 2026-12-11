package com.gmweb.queryexecution.approval;

import java.util.List;
import java.util.Objects;

/**
 * 审批摘要展示投影（R3 §3.3；H20-EXPORT-APPROVAL-HTTP-SUMMARY / R1）。
 *
 * <p>只承载受理时一次性冻结的展示事实：两轴规模类别/数值/展示上界、受控原因、
 * 字段投影、范围分类、格式可执行性。它<b>不是</b>审批事实来源：不进入
 * {@link ApprovalFactSnapshot}、不参与 {@link ApprovalFingerprintCalculator}、
 * 不参与授权/CAS/claim/A6/预算/审计，也不构成第二指纹。
 *
 * <p>明确排除且无槽位可存放：过滤值、字段值、question 文本、连接串、凭据、
 * 完整规范字节、任何指纹。缺字段/未知枚举/非法数值由
 * {@link ApprovalSummaryCodec} 在编解码两侧对称拒绝，本类型只保证值级不变量。
 *
 * @param estimateRows 行规模投影（受理时冻结，不按当前配置重算）
 * @param estimateBytes 字节规模投影（同上）
 * @param reasons 判定原因枚举名列表；保持 {@link ApprovalDecision#reasons()} 原有顺序，
 *     免审保留 {@link ApprovalReason#NONE_REQUIRED}，不允许重复
 * @param fieldProfile 受理时字段 EXPORT 维度投影
 * @param scopeCategory 受理时主体/数据范围分类（与 RBAC resource scope 不是同一概念）
 * @param formatExecutable 受理时 {@link ExportFormat#executable()} 快照
 */
public record ApprovalSummary(
    EstimateSize estimateRows,
    EstimateSize estimateBytes,
    List<ApprovalReason> reasons,
    FieldExportProfile fieldProfile,
    ScopeCategory scopeCategory,
    boolean formatExecutable) {

  public ApprovalSummary {
    Objects.requireNonNull(estimateRows, "estimateRows");
    Objects.requireNonNull(estimateBytes, "estimateBytes");
    Objects.requireNonNull(fieldProfile, "fieldProfile");
    Objects.requireNonNull(scopeCategory, "scopeCategory");
    Objects.requireNonNull(reasons, "reasons 缺失：判定原因至少一项");
    reasons = List.copyOf(reasons);
    if (reasons.isEmpty()) throw new IllegalArgumentException("摘要必须携带至少一个受控原因");
    if (new java.util.LinkedHashSet<>(reasons).size() != reasons.size())
      throw new IllegalArgumentException("摘要原因不允许重复");
  }

  /** 单轴规模类别；枚举名即 schema 字面量，未知名称一律拒绝。 */
  public enum Kind {
    /** 精确值（{@link SizeEstimate.Exact}）。 */
    EXACT,
    /** 确定性上界（{@link SizeEstimate.UpperBound}）。 */
    UPPER_BOUND,
    /** 未知规模（{@link SizeEstimate.Unknown}）：不伪造 0，value 必须为 null。 */
    UNKNOWN
  }

  /**
   * 单轴规模投影：类别 + 可选数值 + 展示用保守上界。
   *
   * <p>Known（EXACT/UPPER_BOUND）时 {@code value} 非空且 {@code displayUpper == value}；
   * UNKNOWN 时 {@code value == null}，{@code displayUpper} 为受理时冻结的保守上界
   * {@code min(冻结预算上限, 受理时 ExecutionLimits 上限)}，不是当前配置重算值。
   *
   * @param kind 规模类别
   * @param value 已知数值；UNKNOWN 必须为 null，非负
   * @param displayUpper 展示上界；非负，Known 时必须等于 value
   */
  public record EstimateSize(Kind kind, Long value, long displayUpper) {

    public EstimateSize {
      Objects.requireNonNull(kind, "kind");
      if (kind == Kind.UNKNOWN) {
        if (value != null) throw new IllegalArgumentException("UNKNOWN 的 value 必须为 null");
      } else {
        if (value == null) throw new IllegalArgumentException("Known 的 value 不可为 null");
        if (value < 0) throw new IllegalArgumentException("估计值必须为非负整数");
        if (displayUpper != value)
          throw new IllegalArgumentException("Known 的 displayUpper 必须等于 value");
      }
      if (displayUpper < 0) throw new IllegalArgumentException("displayUpper 必须为非负整数");
    }

    /** 由已验收估计模型投影单轴；类别与数值一一对应，不改写任何事实。 */
    public static EstimateSize of(SizeEstimate estimate, long unknownDisplayUpper) {
      Objects.requireNonNull(estimate, "estimate");
      if (estimate instanceof SizeEstimate.Exact exact)
        return new EstimateSize(Kind.EXACT, exact.value(), exact.value());
      if (estimate instanceof SizeEstimate.UpperBound bound)
        return new EstimateSize(Kind.UPPER_BOUND, bound.value(), bound.value());
      return new EstimateSize(Kind.UNKNOWN, null, unknownDisplayUpper);
    }
  }
}
