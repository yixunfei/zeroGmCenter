package com.gmweb.queryexecution.approval;

/**
 * 创建时四步预算归一化（R5 §4.1–4.2，唯一顺序）。
 *
 * <ol>
 *   <li>原始显式正请求值超过可批准硬天花板 H 即拒绝，不截小后接受；
 *       H 未配置时按当前执行上限作保守硬上界兜底（P-4 实施门禁）。
 *   <li>min 归一化：allowed = min(显式正请求或不指定、当前执行上限、已配置 H)。
 *       0/缺省不参与收紧；分支表达不指定，不构造正无穷、不做可能溢出的加减乘法。
 *   <li>校验归一化 rows&gt;=1、bytes&gt;=1024，不足即拒绝。
 *   <li>成功仅生成一次冻结预算。
 * </ol>
 *
 * 同一输入及配置快照得到稳定结果；本归一化器无状态、不持可变配置引用。
 */
public final class ApprovalBudgetNormalizer {

  private ApprovalBudgetNormalizer() {}

  /** 归一化结果：成功携带冻结预算，拒绝携带受控原因。 */
  public sealed interface Outcome {
    record Normalized(ApprovalBudget budget) implements Outcome {}

    record Rejected(ApprovalReason reason) implements Outcome {}
  }

  /**
   * @param requestedRows 原始请求行上限（0=不指定；负值已由输入对象拒绝）
   * @param requestedBytes 原始请求字节上限（0=不指定）
   * @param limitsRows 当前执行行上限（合法配置）
   * @param limitsBytes 当前执行字节上限（合法配置）
   * @param ceilingRows 已配置可批准行硬天花板；{@code null}=未配置，按 limits 兜底
   * @param ceilingBytes 已配置可批准字节硬天花板；同上
   */
  public static Outcome normalize(
      long requestedRows,
      long requestedBytes,
      long limitsRows,
      long limitsBytes,
      Long ceilingRows,
      Long ceilingBytes) {

    // 步骤①：原始显式正请求先与硬天花板比较（H 缺省时当前 ExecutionLimits 为硬上界）。
    long effectiveCeilingRows = ceilingRows != null ? ceilingRows : limitsRows;
    long effectiveCeilingBytes = ceilingBytes != null ? ceilingBytes : limitsBytes;
    if (requestedRows > 0 && requestedRows > effectiveCeilingRows)
      return new Outcome.Rejected(ApprovalReason.REQUEST_EXCEEDS_HARD_CEILING);
    if (requestedBytes > 0 && requestedBytes > effectiveCeilingBytes)
      return new Outcome.Rejected(ApprovalReason.REQUEST_EXCEEDS_HARD_CEILING);

    // 步骤②：min 归一化；0/缺省分支表达，不构造正无穷。
    long allowedRows = Math.min(limitsRows, effectiveCeilingRows);
    if (requestedRows > 0) allowedRows = Math.min(allowedRows, requestedRows);
    long allowedBytes = Math.min(limitsBytes, effectiveCeilingBytes);
    if (requestedBytes > 0) allowedBytes = Math.min(allowedBytes, requestedBytes);

    // 步骤③：归一化下限校验；精确相等可接受。
    if (allowedRows < 1 || allowedBytes < 1024)
      return new Outcome.Rejected(ApprovalReason.BUDGET_BELOW_MINIMUM);

    // 步骤④：生成一次冻结预算。
    return new Outcome.Normalized(new ApprovalBudget(allowedRows, allowedBytes));
  }
}
