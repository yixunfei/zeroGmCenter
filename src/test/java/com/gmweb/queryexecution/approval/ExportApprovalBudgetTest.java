package com.gmweb.queryexecution.approval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 四步预算归一化定向测试（R5 §4.1–4.2）。fixture 数值仅测试用，
 * 不是生产配置（P-1/P-4 未确认）。
 */
class ExportApprovalBudgetTest {

  // ---- 0/缺省与负输入 ----

  @Test
  void zeroOrAbsentRequestDoesNotTighten() {
    var outcome = ApprovalBudgetNormalizer.normalize(0, 0, 100_000, 50_000_000, null, null);
    assertThat(((ApprovalBudgetNormalizer.Outcome.Normalized) outcome).budget())
        .isEqualTo(new ApprovalBudget(100_000, 50_000_000));
  }

  @Test
  void negativeRequestIsRejectedAtFactsConstruction() {
    assertThatThrownBy(() -> facts(-1, 0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("requestedMaxRows");
    assertThatThrownBy(() -> facts(0, -1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("requestedMaxBytes");
  }

  // ---- 步骤①：原始显式正请求越硬天花板即 REJECT，不能 min 截小后接受 ----

  @Test
  void explicitRequestAboveHardCeilingRejectsEvenWhenMinWouldTighten() {
    // 显式请求 200_000 > 已配置天花板 150_000；若错误地先 min(200k, 100k limits, 150k)=100k 本可"接受"，
    // 本反例证明必须先比原始请求与天花板。
    var outcome = ApprovalBudgetNormalizer.normalize(200_000, 0, 100_000, 50_000_000, 150_000L, null);
    assertThat(outcome)
        .isEqualTo(new ApprovalBudgetNormalizer.Outcome.Rejected(ApprovalReason.REQUEST_EXCEEDS_HARD_CEILING));
  }

  @Test
  void explicitBytesRequestAboveHardCeilingRejects() {
    var outcome = ApprovalBudgetNormalizer.normalize(0, 60_000_000, 100_000, 50_000_000, null, 55_000_000L);
    assertThat(outcome)
        .isEqualTo(new ApprovalBudgetNormalizer.Outcome.Rejected(ApprovalReason.REQUEST_EXCEEDS_HARD_CEILING));
  }

  @Test
  void requestExactlyAtHardCeilingAccepted() {
    var outcome = ApprovalBudgetNormalizer.normalize(150_000, 0, 100_000, 50_000_000, 150_000L, null);
    // min(150k, 100k limits, 150k ceiling) = 100k，请求未超天花板，正常收紧
    assertThat(((ApprovalBudgetNormalizer.Outcome.Normalized) outcome).budget().rows())
        .isEqualTo(100_000);
  }

  // ---- 步骤②：合法 min 收紧；当前执行上限低于显式请求但请求未超更高天花板 ----

  @Test
  void legalMinTightensToLowestOfRequestLimitsCeiling() {
    // limits 100k < 显式请求 120k < 天花板 150k：按 min 正常收紧到 limits，不混淆两种上限
    var outcome = ApprovalBudgetNormalizer.normalize(120_000, 0, 100_000, 50_000_000, 150_000L, null);
    assertThat(((ApprovalBudgetNormalizer.Outcome.Normalized) outcome).budget().rows())
        .isEqualTo(100_000);
  }

  @Test
  void configuredCeilingBelowLimitsTightensFurther() {
    var outcome = ApprovalBudgetNormalizer.normalize(0, 0, 100_000, 50_000_000, 80_000L, 40_000_000L);
    assertThat(((ApprovalBudgetNormalizer.Outcome.Normalized) outcome).budget())
        .isEqualTo(new ApprovalBudget(80_000, 40_000_000));
  }

  // ---- 缺省天花板兜底（P-4 保守语义）----

  @Test
  void absentCeilingFallsBackToExecutionLimitsAsHardBound() {
    // 天花板未配置：当前 ExecutionLimits 即硬上界，显式请求超过即 REJECT
    var outcome = ApprovalBudgetNormalizer.normalize(100_001, 0, 100_000, 50_000_000, null, null);
    assertThat(outcome)
        .isEqualTo(new ApprovalBudgetNormalizer.Outcome.Rejected(ApprovalReason.REQUEST_EXCEEDS_HARD_CEILING));
  }

  // ---- 步骤③：rows>=1 / bytes>=1024 边界及不足 ----

  @Test
  void minimumBoundariesAccepted() {
    var outcome = ApprovalBudgetNormalizer.normalize(1, 1024, 100_000, 50_000_000, null, null);
    assertThat(((ApprovalBudgetNormalizer.Outcome.Normalized) outcome).budget())
        .isEqualTo(new ApprovalBudget(1, 1024));
  }

  @Test
  void belowMinimumRejected() {
    // 显式字节请求 512 < 1024：归一化后不可执行
    var outcome = ApprovalBudgetNormalizer.normalize(1, 512, 100_000, 50_000_000, null, null);
    assertThat(outcome)
        .isEqualTo(new ApprovalBudgetNormalizer.Outcome.Rejected(ApprovalReason.BUDGET_BELOW_MINIMUM));
  }

  // ---- Long 边界无溢出 ----

  @Test
  void longMaxValuesDoNotOverflowOrFabricateInfinity() {
    // 显式 Long.MAX_VALUE 请求越天花板即拒，不做加减乘法
    var over = ApprovalBudgetNormalizer.normalize(Long.MAX_VALUE, Long.MAX_VALUE, 100_000, 50_000_000, null, null);
    assertThat(over)
        .isEqualTo(new ApprovalBudgetNormalizer.Outcome.Rejected(ApprovalReason.REQUEST_EXCEEDS_HARD_CEILING));
    // 天花板 Long.MAX_VALUE 且请求 Long.MAX_VALUE：恰等可接受，min 收紧到 limits
    var at = ApprovalBudgetNormalizer.normalize(
        Long.MAX_VALUE, Long.MAX_VALUE, 100_000, 50_000_000, Long.MAX_VALUE, Long.MAX_VALUE);
    assertThat(((ApprovalBudgetNormalizer.Outcome.Normalized) at).budget())
        .isEqualTo(new ApprovalBudget(100_000, 50_000_000));
  }

  // ---- 输入对象校验：非法上限/空规则版本/非法配置与缺省分开 ----

  @Test
  void invalidConfigDistinguishedFromAbsent() {
    assertThatThrownBy(() -> new ApprovalRuleConfig(0L, null, null, null, "v1", null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ApprovalRuleConfig(null, null, -5L, null, "v1", null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ApprovalRuleConfig(null, null, null, null, " ", null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("规则版本");
    // 全缺省 + 非空版本：合法
    var cfg = new ApprovalRuleConfig(null, null, null, null, "v1", null);
    assertThat(cfg.exemptFromApproval()).isEmpty();
  }

  @Test
  void invalidExecutionLimitsRejectedAtFactsConstruction() {
    var rules = new ApprovalRuleConfig(null, null, null, null, "v1", null);
    assertThatThrownBy(
            () ->
                new ApprovalFacts(
                    ExportFormat.CSV, true, FieldExportProfile.CLEAN, false, false,
                    ScopeCategory.SELF_SINGLE_GAME,
                    SizeEstimate.exact(1), SizeEstimate.exact(1024),
                    0, 0, 0, 50_000_000, rules))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new ApprovalFacts(
                    ExportFormat.CSV, true, FieldExportProfile.CLEAN, false, false,
                    ScopeCategory.SELF_SINGLE_GAME,
                    SizeEstimate.exact(1), SizeEstimate.exact(1024),
                    0, 0, 100_000, 100, rules))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void negativeEstimateRejectedAtConstruction() {
    assertThatThrownBy(() -> SizeEstimate.exact(-1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> SizeEstimate.upperBound(-1)).isInstanceOf(IllegalArgumentException.class);
  }

  // ---- 结果不可变与稳定性 ----

  @Test
  void configSnapshotDefensivelyCopied() {
    var mutable = new java.util.HashSet<ScopeCategory>();
    mutable.add(ScopeCategory.SELF_SINGLE_GAME);
    var cfg = new ApprovalRuleConfig(10L, 2048L, null, null, "v1", mutable);
    mutable.clear();
    assertThat(cfg.exemptFromApproval()).containsExactly(ScopeCategory.SELF_SINGLE_GAME);
    assertThatThrownBy(() -> cfg.exemptFromApproval().add(ScopeCategory.CROSS_GAME))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  private static ApprovalFacts facts(long reqRows, long reqBytes) {
    var rules = new ApprovalRuleConfig(10L, 2048L, null, null, "v1", Set.of());
    return new ApprovalFacts(
        ExportFormat.CSV, true, FieldExportProfile.CLEAN, false, false,
        ScopeCategory.SELF_SINGLE_GAME,
        SizeEstimate.exact(1), SizeEstimate.exact(1024),
        reqRows, reqBytes, 100_000, 50_000_000, rules);
  }
}
