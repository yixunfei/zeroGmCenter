package com.gmweb.queryexecution.approval;

import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 受理规则配置快照（H20-EXPORT-APPROVAL-ADMISSION-WIRING / R1；R5 §2.3 C-1..C-4、§13 P-1/P-2）。
 *
 * <p>受理门的唯一规则来源：把部署配置解析为已验收 {@link ApprovalRuleConfig}（判定与指纹共用
 * 同一快照，不产生第二指纹/规则来源）。解析遵循已接受保守语义：
 *
 * <ul>
 *   <li>阈值（C-1）未配置 → null：一切非 REJECT 请求 REQUIRED（P-1），绝不缺省放行；</li>
 *   <li>可审批硬上限（C-3）未配置 → null：按当前执行上限兜底（已接受归一化语义）；</li>
 *   <li>免审范围清单（C-4）未配置 → 空集："没有规则"不是免审；仅允许 SELF_SINGLE_GAME
 *       进入清单（由 {@link ApprovalRuleConfig} 构造边界强制）；</li>
 *   <li>规则版本（C-2）空白/缺失 → 构造即失败关闭（fail fast），受理门不运行无版本规则，
 *       也不静默编造版本（H20-ADMISSION-WIRING-RULES-VERSION-01：生产配置无隐式缺省，
 *       缺失或空白一律启动失败；测试须在自身配置显式提供版本）；</li>
 *   <li>P-2 待决期限未配置 → null：PENDING 行不写待决期限（不自动超时），不伪造批准有效期。</li>
 * </ul>
 *
 * <p>非法配置（非正整数、非法类别名）一律在启动期失败，禁止把坏配置当作未配置继续运行。
 */
@Component
public class ExportApprovalAdmissionRules {

  private final ApprovalRuleConfig rules;
  private final Long pendingTtlSeconds;

  public ExportApprovalAdmissionRules(
      @Value("${app.platform.export.approval.rules-version:}") String rulesVersion,
      @Value("${app.platform.export.approval.threshold-rows:}") String thresholdRows,
      @Value("${app.platform.export.approval.threshold-bytes:}") String thresholdBytes,
      @Value("${app.platform.export.approval.max-approvable-rows:}") String maxApprovableRows,
      @Value("${app.platform.export.approval.max-approvable-bytes:}") String maxApprovableBytes,
      @Value("${app.platform.export.approval.exempt-scope-classes:}") String exemptScopeClasses,
      @Value("${app.platform.export.approval.pending-ttl-seconds:}") String pendingTtlSeconds) {
    this.rules =
        new ApprovalRuleConfig(
            positiveOrNull(thresholdRows, "threshold-rows"),
            positiveOrNull(thresholdBytes, "threshold-bytes"),
            positiveOrNull(maxApprovableRows, "max-approvable-rows"),
            positiveOrNull(maxApprovableBytes, "max-approvable-bytes"),
            requireRulesVersion(rulesVersion),
            parseScopeClasses(exemptScopeClasses));
    this.pendingTtlSeconds = positiveOrNull(pendingTtlSeconds, "pending-ttl-seconds");
  }

  /** 受理判定与指纹共用的规则快照（不可变）。 */
  public ApprovalRuleConfig config() {
    return rules;
  }

  /** P-2 待决期限（秒）；null = 未配置，PENDING 行不写待决期限。 */
  public Long pendingTtlSeconds() {
    return pendingTtlSeconds;
  }

  private static String requireRulesVersion(String value) {
    if (value == null || value.isBlank())
      throw new IllegalArgumentException("审批规则版本未配置：受理门失败关闭，禁止无版本受理");
    return value.trim();
  }

  /** 空白 → null（未配置保守语义）；非正整数 → 启动失败，不当未配置。 */
  private static Long positiveOrNull(String value, String name) {
    if (value == null || value.isBlank()) return null;
    long parsed;
    try {
      parsed = Long.parseLong(value.trim());
    } catch (NumberFormatException invalid) {
      throw new IllegalArgumentException(name + " 配置非法：必须是正整数");
    }
    if (parsed <= 0) throw new IllegalArgumentException(name + " 配置非法：0/负数不是无限");
    return parsed;
  }

  /** 逗号分隔类别名 → 枚举集合；空白 → 空集；未知类别名启动失败。 */
  private static Set<ScopeCategory> parseScopeClasses(String value) {
    Set<ScopeCategory> result = new LinkedHashSet<>();
    if (value == null || value.isBlank()) return Set.of();
    for (String token : value.split(",")) {
      String name = token.trim();
      if (name.isEmpty()) continue;
      try {
        result.add(ScopeCategory.valueOf(name));
      } catch (IllegalArgumentException unknown) {
        throw new IllegalArgumentException("免审范围类别配置非法：未知类别 " + name);
      }
    }
    return Set.copyOf(result);
  }
}
