package com.gmweb.queryexecution.approval;

import java.util.List;

/**
 * 三值审批判定结果（R5 §2.1）。明确区分 REJECT / REQUIRED / NOT_REQUIRED；
 * REQUIRED 与 NOT_REQUIRED 携带同一次归一化的不可变冻结预算，
 * REJECT 不携带预算、不可作为可执行批准结果。
 *
 * @param kind 决策种类
 * @param reasons 受控原因类别（按命中顺序；REJECT 全部先于 REQUIRED）
 * @param budget 冻结预算；REJECT 时为 {@code null}
 */
public record ApprovalDecision(
    Kind kind, List<ApprovalReason> reasons, ApprovalBudget budget) {

  public enum Kind {
    REJECT,
    REQUIRED,
    NOT_REQUIRED
  }

  public ApprovalDecision {
    java.util.Objects.requireNonNull(kind, "kind");
    reasons = List.copyOf(java.util.Objects.requireNonNull(reasons, "reasons"));
    if (reasons.isEmpty()) throw new IllegalArgumentException("判定必须携带至少一个受控原因");
    if (kind == Kind.REJECT && budget != null)
      throw new IllegalArgumentException("REJECT 不携带可执行预算");
    if (kind != Kind.REJECT && budget == null)
      throw new IllegalArgumentException("REQUIRED/NOT_REQUIRED 必须携带冻结预算");
  }

  public static ApprovalDecision reject(List<ApprovalReason> reasons) {
    return new ApprovalDecision(Kind.REJECT, reasons, null);
  }

  public static ApprovalDecision required(List<ApprovalReason> reasons, ApprovalBudget budget) {
    return new ApprovalDecision(Kind.REQUIRED, reasons, budget);
  }

  /** 免审结果；原因固定为 NONE_REQUIRED 占位，不虚构命中。 */
  public static ApprovalDecision notRequired(ApprovalBudget budget) {
    return new ApprovalDecision(Kind.NOT_REQUIRED, List.of(ApprovalReason.NONE_REQUIRED), budget);
  }
}
