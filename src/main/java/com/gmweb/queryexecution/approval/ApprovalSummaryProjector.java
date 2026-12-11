package com.gmweb.queryexecution.approval;

import com.gmweb.queryexecution.ExecutionLimits;
import java.util.List;
import java.util.Objects;

/**
 * 受理时审批摘要投影器（R3 §3.3；H20-EXPORT-APPROVAL-HTTP-SUMMARY / R1）。
 *
 * <p>纯函数、无状态、无 IO：只消费同一次受理的 {@link ApprovalFacts}、
 * {@link ApprovalDecision} 与受理时 {@link ExecutionLimits} 快照，把已冻结事实
 * 折叠为展示投影 {@link ApprovalSummary}。不查当前配置、不重算估计、不重算指纹、
 * 不读 SecurityContext/数据库/文件/网络，因此同一输入必得同一摘要。
 *
 * <p>逐轴来源：
 * <ul>
 *   <li>行/字节类别与数值 = {@code facts.rowsEstimate()/bytesEstimate()}（受理时估计）；</li>
 *   <li>UNKNOWN 的展示上界 = {@code min(decision.budget() 对应轴, limits 对应轴)}，
 *       两轴分别取自身预算与自身上限，不与另一轴混算；</li>
 *   <li>reasons = {@code decision.reasons()} 原顺序与枚举名（免审为 {@code NONE_REQUIRED}）；</li>
 *   <li>fieldProfile/scopeCategory = 受理事实枚举；formatExecutable = {@code facts.format().executable()}。</li>
 * </ul>
 *
 * <p>由构造前提保证 {@code decision} 非 REJECT（REJECT 不建行、无预算），因此
 * {@code decision.budget()} 必然存在；本类不把 REJECT 伪造成摘要。
 */
public final class ApprovalSummaryProjector {

  private ApprovalSummaryProjector() {}

  /**
   * 折叠单次受理的冻结事实为展示摘要。
   *
   * @param facts 同一次受理的判定事实（非 null）
   * @param decision 同一次受理的三值判定结果（非 REJECT；必须携带冻结预算）
   * @param admissionLimits 受理时执行上限快照（不做当前配置重读）
   * @return 不可变摘要投影
   * @throws IllegalArgumentException 判定为 REJECT 或无冻结预算（调用方不应建行）
   */
  public static ApprovalSummary project(
      ApprovalFacts facts, ApprovalDecision decision, ExecutionLimits admissionLimits) {
    Objects.requireNonNull(facts, "facts 缺失：摘要投影必需受理事实");
    Objects.requireNonNull(decision, "decision 缺失：摘要投影必需同次判定结果");
    Objects.requireNonNull(admissionLimits, "admissionLimits 缺失：摘要投影必需受理时执行上限");
    if (decision.kind() == ApprovalDecision.Kind.REJECT)
      throw new IllegalArgumentException("REJECT 不建行，不产生摘要投影");
    ApprovalBudget budget = decision.budget();
    if (budget == null) throw new IllegalArgumentException("非 REJECT 判定必须携带冻结预算");

    // 展示上界：两轴各自 min(冻结预算, 受理时上限)；不跨轴借用，不读当前配置。
    long rowsUpper = Math.min(budget.rows(), admissionLimits.rows());
    long bytesUpper = Math.min(budget.bytes(), admissionLimits.bytes());

    List<ApprovalReason> reasons = decision.reasons();
    return new ApprovalSummary(
        ApprovalSummary.EstimateSize.of(facts.rowsEstimate(), rowsUpper),
        ApprovalSummary.EstimateSize.of(facts.bytesEstimate(), bytesUpper),
        reasons,
        facts.fieldProfile(),
        facts.scopeCategory(),
        facts.format().executable());
  }
}
