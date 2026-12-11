package com.gmweb.queryexecution.approval;

import java.util.ArrayList;
import java.util.List;

/**
 * 三值审批判定器（R5 §2.2，次序即优先级，保守优先）。
 *
 * <p>无 IO、无 Spring、无状态；判定只消费 {@link ApprovalFacts} 中的服务端事实
 * 与配置快照，同一输入必得同一结果。
 *
 * <p>判定顺序：
 * <ol>
 *   <li>任一 REJECT 条件命中（含预算归一化拒绝）→ REJECT，优先于一切 REQUIRED 条件；
 *       输出记录全部命中原因，按命中顺序排列。
 *   <li>敏感类别或允许但脱敏命中 → REQUIRED。
 *   <li>行/字节估计（EXACT 与 UPPER_BOUND 均按其数值）&ge; 阈值 → REQUIRED；
 *       恰等必审；每个 Known 维度独立比较，任一达到即命中；另一维度 UNKNOWN
 *       追加 SIZE_UNKNOWN，不淹没已成立的阈值原因。阈值任一未配置按保守规则，
 *       所有非 REJECT 请求 REQUIRED。
 *   <li>行或字节估计 UNKNOWN → REQUIRED；估计只驱动是否审批，不因估计本身 REJECT。
 *   <li>范围类别未在明确启用的免审清单内（含空配置一律 REQUIRED）→ REQUIRED。
 *   <li>均未命中 → NOT_REQUIRED。
 * </ol>
 *
 * 首次领取 strict、在途/恢复、期限/清扫（P-2/P-3/P-6/P-7）均非本模块操作；
 * 不提供按当前配置修改已批准预算/指纹的恢复函数。
 */
public final class ExportApprovalDecider {

  /**
   * 对一份服务端事实做三值判定。
   *
   * @param facts 服务端可信事实（输入对象构造时已拒绝负请求/非法上限/空规则版本）
   * @return 不可变判定结果；REJECT 无预算，REQUIRED/NOT_REQUIRED 携带同一次归一化预算
   */
  public ApprovalDecision decide(ApprovalFacts facts) {
    java.util.Objects.requireNonNull(facts, "facts");

    // ---- 规则 1：REJECT 收集（预算拒绝在归一化后并入，同列按命中顺序）----
    List<ApprovalReason> rejects = new ArrayList<>();
    if (!facts.exportRequestPermitted()) rejects.add(ApprovalReason.PERMISSION_DENIED);
    if (facts.fieldProfile() == FieldExportProfile.DENIED)
      rejects.add(ApprovalReason.FIELD_EXPORT_DENIED);
    // 仅 HTTP 类源承担完整分页能力要求；非 HTTP 源不被错误要求 HTTP 分页。
    if (facts.sourceHttp() && !facts.completeHttpPagination())
      rejects.add(ApprovalReason.INCOMPLETE_HTTP_PAGINATION);
    if (!facts.format().executable()) rejects.add(ApprovalReason.FORMAT_NOT_EXECUTABLE);

    // ---- 预算归一化（四步唯一顺序）----
    var outcome =
        ApprovalBudgetNormalizer.normalize(
            facts.requestedMaxRows(),
            facts.requestedMaxBytes(),
            facts.currentExecutionLimitsRows(),
            facts.currentExecutionLimitsBytes(),
            facts.rules().maxApprovableRows(),
            facts.rules().maxApprovableBytes());

    if (outcome instanceof ApprovalBudgetNormalizer.Outcome.Rejected rejected) {
      rejects.add(rejected.reason());
      return ApprovalDecision.reject(List.copyOf(rejects));
    }
    if (!rejects.isEmpty()) return ApprovalDecision.reject(List.copyOf(rejects));

    ApprovalBudget budget = ((ApprovalBudgetNormalizer.Outcome.Normalized) outcome).budget();

    // ---- 规则 2：敏感字段（与规模无关）----
    List<ApprovalReason> required = new ArrayList<>();
    if (facts.fieldProfile() == FieldExportProfile.SENSITIVE_OR_MASKED)
      required.add(ApprovalReason.SENSITIVE_FIELDS);

    // ---- 规则 3/4：规模阈值与 UNKNOWN（恰等必审；任一阈值未配置保守）----
    // H20-POLICY-SIZE-PRIORITY-01 修复：每个 Known 维度独立与对应阈值比较，
    // 任一达到先记录 SIZE_AT_OR_ABOVE_THRESHOLD；如有 UNKNOWN 维度随后补充记录。
    // 两个 Known 均未达阈值时不记录规模原因；阈值任一缺省仍 THRESHOLD_UNCONFIGURED 保守。
    Long tRows = facts.rules().thresholdRows();
    Long tBytes = facts.rules().thresholdBytes();
    if (tRows == null || tBytes == null) {
      required.add(ApprovalReason.THRESHOLD_UNCONFIGURED);
    } else {
      boolean atOrAboveThreshold = false;
      if (facts.rowsEstimate() instanceof SizeEstimate.Known rowsKnown
          && rowsKnown.value() >= tRows) atOrAboveThreshold = true;
      if (facts.bytesEstimate() instanceof SizeEstimate.Known bytesKnown
          && bytesKnown.value() >= tBytes) atOrAboveThreshold = true;
      if (atOrAboveThreshold) required.add(ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD);
      if (!(facts.rowsEstimate() instanceof SizeEstimate.Known)
          || !(facts.bytesEstimate() instanceof SizeEstimate.Known))
        required.add(ApprovalReason.SIZE_UNKNOWN);
    }

    // ---- 规则 5：范围（空配置/未启用类别一律 REQUIRED）----
    if (!facts.rules().exemptFromApproval().contains(facts.scopeCategory()))
      required.add(ApprovalReason.SCOPE_REQUIRES_APPROVAL);

    // ---- 规则 6：均未命中才免审 ----
    if (!required.isEmpty()) return ApprovalDecision.required(List.copyOf(required), budget);
    return ApprovalDecision.notRequired(budget);
  }
}
