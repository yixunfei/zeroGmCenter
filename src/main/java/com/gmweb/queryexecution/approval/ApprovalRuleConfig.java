package com.gmweb.queryexecution.approval;

/**
 * 创建时审批规则配置快照（R5 §2.3 C-1..C-4、§13 P-1/P-4）。
 *
 * <p>不可变值对象；判定结果冻结后不再持有本对象引用。缺省与非法配置分开：
 * 阈值/硬天花板以 {@code Long} 表达，{@code null} 为未配置（保守语义），
 * 非正值为非法配置，构造即拒绝，不把 0 或负配置当作无限。
 *
 * @param thresholdRows 行审批阈值（C-1）；{@code null}=未配置→一切非 REJECT 请求 REQUIRED
 * @param thresholdBytes 字节审批阈值（C-1）；同上
 * @param maxApprovableRows 可批准行硬天花板（C-3）；{@code null}=未配置→按当前执行上限兜底
 * @param maxApprovableBytes 可批准字节硬天花板（C-3）；同上
 * @param rulesVersion 审批规则版本（C-2），必须非空非空白
 * @param exemptFromApproval 规则配置明确免审的范围类别清单（C-4 启用子集）；
 *     空配置 = 全部 REQUIRED，"没有规则"不是免审
 */
public record ApprovalRuleConfig(
    Long thresholdRows,
    Long thresholdBytes,
    Long maxApprovableRows,
    Long maxApprovableBytes,
    String rulesVersion,
    java.util.Set<ScopeCategory> exemptFromApproval) {

  public ApprovalRuleConfig {
    requirePositive(thresholdRows, "thresholdRows");
    requirePositive(thresholdBytes, "thresholdBytes");
    requirePositive(maxApprovableRows, "maxApprovableRows");
    requirePositive(maxApprovableBytes, "maxApprovableBytes");
    if (rulesVersion == null || rulesVersion.isBlank())
      throw new IllegalArgumentException("审批规则版本必须非空");
    // 防御复制：结果对象不得因调用方后续修改原集合而改变判定快照
    exemptFromApproval =
        exemptFromApproval == null ? java.util.Set.of() : java.util.Set.copyOf(exemptFromApproval);
    // 仅 SELF_SINGLE_GAME 可配置免审（H20-POLICY-SCOPE-EXEMPTION-01 修复）：
    // 必审域类别进入免审清单即非法配置，拒绝构造，防止合法输入把必审域反转成免审。
    for (ScopeCategory category : exemptFromApproval) {
      if (category != ScopeCategory.SELF_SINGLE_GAME)
        throw new IllegalArgumentException("免审范围类别非法：仅 SELF_SINGLE_GAME 可免审，收到 " + category);
    }
  }

  private static void requirePositive(Long value, String name) {
    if (value != null && value <= 0)
      throw new IllegalArgumentException(name + " 配置必须为正数，0/负不是无限");
  }
}
