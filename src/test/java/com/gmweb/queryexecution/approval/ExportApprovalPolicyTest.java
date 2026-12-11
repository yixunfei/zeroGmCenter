package com.gmweb.queryexecution.approval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 三值审批判定定向测试（R5 §2.2，次序即优先级）。fixture 数值仅测试用，
 * 不是生产配置（P-1..P-7 未确认）。
 */
class ExportApprovalPolicyTest {

  static final long LIMITS_ROWS = 100_000;
  static final long LIMITS_BYTES = 50_000_000;

  final ExportApprovalDecider decider = new ExportApprovalDecider();

  // ---- 共享 fixture：全绿基线，单字段按需覆盖 ----
  // 生产 Builder 已删除（H20-POLICY-FACTS-DEFAULT-01）：本测试 fixture 是
  // 测试专用组装器，十三项服务端事实全部显式赋值，无可省略字段；
  // 遗漏必需事实的负例不经本 fixture，直接对规范构造器断言拒绝。

  static ApprovalRuleConfig baseRules() {
    return new ApprovalRuleConfig(
        5_000L, 1_000_000L, 200_000L, 80_000_000L, "rules-v1",
        Set.of(ScopeCategory.SELF_SINGLE_GAME));
  }

  static final class Fixture {
    private ExportFormat format = ExportFormat.CSV;
    private boolean exportRequestPermitted = true;
    private FieldExportProfile fieldProfile = FieldExportProfile.CLEAN;
    private boolean sourceHttp = false;
    private boolean completeHttpPagination = false;
    private ScopeCategory scopeCategory = ScopeCategory.SELF_SINGLE_GAME;
    private SizeEstimate rowsEstimate = SizeEstimate.exact(100);
    private SizeEstimate bytesEstimate = SizeEstimate.exact(10_000);
    private long requestedMaxRows;
    private long requestedMaxBytes;
    private long currentExecutionLimitsRows = LIMITS_ROWS;
    private long currentExecutionLimitsBytes = LIMITS_BYTES;
    private ApprovalRuleConfig rules = baseRules();

    Fixture format(ExportFormat v) { format = v; return this; }
    Fixture exportRequestPermitted(boolean v) { exportRequestPermitted = v; return this; }
    Fixture fieldProfile(FieldExportProfile v) { fieldProfile = v; return this; }
    Fixture sourceHttp(boolean v) { sourceHttp = v; return this; }
    Fixture completeHttpPagination(boolean v) { completeHttpPagination = v; return this; }
    Fixture scopeCategory(ScopeCategory v) { scopeCategory = v; return this; }
    Fixture rowsEstimate(SizeEstimate v) { rowsEstimate = v; return this; }
    Fixture bytesEstimate(SizeEstimate v) { bytesEstimate = v; return this; }
    Fixture requestedMaxRows(long v) { requestedMaxRows = v; return this; }
    Fixture requestedMaxBytes(long v) { requestedMaxBytes = v; return this; }
    Fixture currentExecutionLimitsRows(long v) { currentExecutionLimitsRows = v; return this; }
    Fixture currentExecutionLimitsBytes(long v) { currentExecutionLimitsBytes = v; return this; }
    Fixture rules(ApprovalRuleConfig v) { rules = v; return this; }

    ApprovalFacts build() {
      return new ApprovalFacts(
          format, exportRequestPermitted, fieldProfile, sourceHttp, completeHttpPagination,
          scopeCategory, rowsEstimate, bytesEstimate, requestedMaxRows, requestedMaxBytes,
          currentExecutionLimitsRows, currentExecutionLimitsBytes, rules);
    }
  }

  static Fixture base() {
    return new Fixture();
  }

  // ---- H20-POLICY-FACTS-DEFAULT-01：必需服务端事实不得缺省 ----

  /** 只替换对象型事实的构造助手：布尔/限额取全绿显式值。 */
  private static ApprovalFacts objectFacts(
      ExportFormat format,
      FieldExportProfile fieldProfile,
      ScopeCategory scopeCategory,
      SizeEstimate rowsEstimate,
      SizeEstimate bytesEstimate,
      ApprovalRuleConfig rules) {
    return new ApprovalFacts(
        format, true, fieldProfile, false, false, scopeCategory,
        rowsEstimate, bytesEstimate, 0, 0, LIMITS_ROWS, LIMITS_BYTES, rules);
  }

  @Test
  void canonicalConstructorRejectsMissingObjectFacts() {
    // V01 missing_fields / missing_scope 红例映射：对象型必需事实缺失即输入错误，
    // 不得缺省为 CLEAN / SELF_SINGLE_GAME / 已配置规则。
    var rows = SizeEstimate.exact(1);
    var bytes = SizeEstimate.exact(1024);
    assertThatThrownBy(() -> objectFacts(
        null, FieldExportProfile.CLEAN, ScopeCategory.SELF_SINGLE_GAME, rows, bytes, baseRules()))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("format");
    assertThatThrownBy(() -> objectFacts(
        ExportFormat.CSV, null, ScopeCategory.SELF_SINGLE_GAME, rows, bytes, baseRules()))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("fieldProfile");
    assertThatThrownBy(() -> objectFacts(
        ExportFormat.CSV, FieldExportProfile.CLEAN, null, rows, bytes, baseRules()))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("scopeCategory");
    assertThatThrownBy(() -> objectFacts(
        ExportFormat.CSV, FieldExportProfile.CLEAN, ScopeCategory.SELF_SINGLE_GAME,
        null, bytes, baseRules()))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("rowsEstimate");
    assertThatThrownBy(() -> objectFacts(
        ExportFormat.CSV, FieldExportProfile.CLEAN, ScopeCategory.SELF_SINGLE_GAME,
        rows, null, baseRules()))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("bytesEstimate");
    assertThatThrownBy(() -> objectFacts(
        ExportFormat.CSV, FieldExportProfile.CLEAN, ScopeCategory.SELF_SINGLE_GAME,
        rows, bytes, null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("rules");
  }

  @Test
  void booleanFactsAndExecutionLimitsHaveNoOmissionForm() {
    // V01 missing_permission / missing_source / missing_limitsRows / missing_limitsBytes
    // 红例映射：布尔事实（exportRequestPermitted、sourceHttp、completeHttpPagination）
    // 与执行限额（long）在规范构造器中不存在省略形态——未采集方无法构造出
    // "默认许可 / 默认非 HTTP 源 / 捏造限额"；未提供限额只能显式给出域外值并被拒绝。
    // 域外限额构造即拒（V01 捏造缺省 1 行/1024 字节的镜像边界）：
    assertThatThrownBy(() -> limitsFacts(0, LIMITS_BYTES))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> limitsFacts(LIMITS_ROWS, 1023))
        .isInstanceOf(IllegalArgumentException.class);
    // 显式无许可/显式 HTTP 源不完整分页仍按 REJECT 分支（与下方既有分支测试一致）：
    assertThat(decider.decide(base().exportRequestPermitted(false).build()).kind())
        .isEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(decider.decide(
            base().sourceHttp(true).completeHttpPagination(false).build()).kind())
        .isEqualTo(ApprovalDecision.Kind.REJECT);
  }

  private static ApprovalFacts limitsFacts(long limitsRows, long limitsBytes) {
    return new ApprovalFacts(
        ExportFormat.CSV, true, FieldExportProfile.CLEAN, false, false,
        ScopeCategory.SELF_SINGLE_GAME, SizeEstimate.exact(1), SizeEstimate.exact(1024),
        0, 0, limitsRows, limitsBytes, baseRules());
  }

  // ---- H20-POLICY-SCOPE-EXEMPTION-01：免审清单只接受 SELF_SINGLE_GAME ----

  @Test
  void exemptListRejectsAllNonSelfScopeCategories() {
    // V01 exempt_CROSS_GAME / exempt_CROSS_ENVIRONMENT / exempt_SCHEDULED_ON_BEHALF
    // 三红例映射：域外类别进入免审清单即非法配置，构造拒绝；
    // 必审域不能被合法输入配置反转为免审域。
    for (ScopeCategory illegal : new ScopeCategory[] {
        ScopeCategory.CROSS_GAME, ScopeCategory.CROSS_ENVIRONMENT,
        ScopeCategory.SCHEDULED_ON_BEHALF}) {
      assertThatThrownBy(() -> rulesWithExempt(Set.of(illegal)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(illegal.name());
    }
    // 全枚举集合（V01 探针形态）同样拒绝：
    assertThatThrownBy(() -> rulesWithExempt(Set.of(ScopeCategory.values())))
        .isInstanceOf(IllegalArgumentException.class);
    // 合法形态仅有：空集（全部 REQUIRED）或仅 SELF_SINGLE_GAME。
    assertThat(rulesWithExempt(Set.of()).exemptFromApproval()).isEmpty();
    assertThat(rulesWithExempt(Set.of(ScopeCategory.SELF_SINGLE_GAME)).exemptFromApproval())
        .containsExactly(ScopeCategory.SELF_SINGLE_GAME);
  }

  private static ApprovalRuleConfig rulesWithExempt(Set<ScopeCategory> exempt) {
    return new ApprovalRuleConfig(5_000L, 1_000_000L, null, null, "rules-v1", exempt);
  }

  // ---- H20-POLICY-SIZE-PRIORITY-01：Known 达阈值原因先于 UNKNOWN ----

  @Test
  void knownRowsAtThresholdWithUnknownBytesReportsThresholdFirst() {
    // V01 known_rows_at_threshold_unknown_bytes 红例映射：行 EXACT 恰等阈值、
    // 字节 UNKNOWN → REQUIRED，且 SIZE_AT_OR_ABOVE_THRESHOLD 在 SIZE_UNKNOWN 之前。
    var d = decider.decide(
        base().rowsEstimate(SizeEstimate.exact(5_000))
            .bytesEstimate(SizeEstimate.unknown()).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons())
        .containsExactly(
            ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD, ApprovalReason.SIZE_UNKNOWN);
  }

  @Test
  void unknownRowsWithKnownBytesAtThresholdReportsThresholdFirst() {
    // V01 unknown_rows_known_bytes_at_threshold 红例映射：行 UNKNOWN、
    // 字节 UPPER_BOUND 恰等阈值 → REQUIRED，阈值原因在前。
    var d = decider.decide(
        base().rowsEstimate(SizeEstimate.unknown())
            .bytesEstimate(SizeEstimate.upperBound(1_000_000)).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons())
        .containsExactly(
            ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD, ApprovalReason.SIZE_UNKNOWN);
  }

  // ---- 正常 NOT_REQUIRED ----

  @Test
  void cleanSmallInScopeRequestIsNotRequired() {
    var d = decider.decide(base().build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.NOT_REQUIRED);
    assertThat(d.reasons()).containsExactly(ApprovalReason.NONE_REQUIRED);
    assertThat(d.budget()).isEqualTo(new ApprovalBudget(LIMITS_ROWS, LIMITS_BYTES));
  }

  // ---- 规模阈值：下 / 等 / 上（行与字节各一组）----

  @Test
  void rowsBelowThresholdIsNotRequired() {
    var d = decider.decide(base().rowsEstimate(SizeEstimate.exact(4_999)).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.NOT_REQUIRED);
  }

  @Test
  void rowsExactlyAtThresholdIsRequired() {
    var d = decider.decide(base().rowsEstimate(SizeEstimate.exact(5_000)).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).containsExactly(ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD);
  }

  @Test
  void rowsAboveThresholdIsRequired() {
    var d = decider.decide(base().rowsEstimate(SizeEstimate.exact(5_001)).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).containsExactly(ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD);
  }

  @Test
  void bytesBelowThresholdIsNotRequired() {
    var d = decider.decide(base().bytesEstimate(SizeEstimate.exact(999_999)).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.NOT_REQUIRED);
  }

  @Test
  void bytesExactlyAtThresholdIsRequired() {
    var d = decider.decide(base().bytesEstimate(SizeEstimate.exact(1_000_000)).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).containsExactly(ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD);
  }

  @Test
  void bytesAboveThresholdIsRequired() {
    var d = decider.decide(base().bytesEstimate(SizeEstimate.exact(1_000_001)).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).containsExactly(ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD);
  }

  // ---- UPPER_BOUND 按其数值；UNKNOWN 保守 ----

  @Test
  void upperBoundComparedByItsBound() {
    var below =
        decider.decide(base().rowsEstimate(SizeEstimate.upperBound(4_999)).build());
    assertThat(below.kind()).isEqualTo(ApprovalDecision.Kind.NOT_REQUIRED);
    var at = decider.decide(base().rowsEstimate(SizeEstimate.upperBound(5_000)).build());
    assertThat(at.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(at.reasons()).contains(ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD);
  }

  @Test
  void unknownRowEstimateIsRequired() {
    var d = decider.decide(base().rowsEstimate(SizeEstimate.unknown()).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).containsExactly(ApprovalReason.SIZE_UNKNOWN);
  }

  @Test
  void unknownByteEstimateIsRequired() {
    var d = decider.decide(base().bytesEstimate(SizeEstimate.unknown()).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).containsExactly(ApprovalReason.SIZE_UNKNOWN);
  }

  @Test
  void estimateAboveFrozenBudgetAffectsApprovalNotRejection() {
    // 显式请求 1 万行（归一化预算 1 万），估计 EXACT 5000 万行：REQUIRED 而非 REJECT，
    // 估计只驱动是否审批，执行侧由预算边界失败闭合。
    var d = decider.decide(base().requestedMaxRows(10_000).rowsEstimate(SizeEstimate.exact(50_000_000)).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).contains(ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD);
    assertThat(d.budget().rows()).isEqualTo(10_000);
  }

  // ---- 阈值未配置保守 REQUIRED（P-1 未定）----

  @Test
  void unconfiguredThresholdsMakeEveryNonRejectRequired() {
    var rules =
        new ApprovalRuleConfig(
            null, null, null, null, "rules-v1", Set.of(ScopeCategory.SELF_SINGLE_GAME));
    var d = decider.decide(base().rules(rules).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).contains(ApprovalReason.THRESHOLD_UNCONFIGURED);
  }

  @Test
  void partiallyConfiguredThresholdsAreStillConservative() {
    var rules =
        new ApprovalRuleConfig(
            5_000L, null, null, null, "rules-v1", Set.of(ScopeCategory.SELF_SINGLE_GAME));
    var d = decider.decide(base().rules(rules).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).contains(ApprovalReason.THRESHOLD_UNCONFIGURED);
  }

  // ---- 敏感/脱敏 ----

  @Test
  void sensitiveOrMaskedFieldsAreRequiredRegardlessOfSize() {
    var d = decider.decide(base().fieldProfile(FieldExportProfile.SENSITIVE_OR_MASKED).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).contains(ApprovalReason.SENSITIVE_FIELDS);
  }

  // ---- 范围 ----

  @Test
  void crossGameScopeIsRequired() {
    var d = decider.decide(base().scopeCategory(ScopeCategory.CROSS_GAME).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).contains(ApprovalReason.SCOPE_REQUIRES_APPROVAL);
  }

  @Test
  void scheduledOnBehalfIsRequired() {
    var d = decider.decide(base().scopeCategory(ScopeCategory.SCHEDULED_ON_BEHALF).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).contains(ApprovalReason.SCOPE_REQUIRES_APPROVAL);
  }

  @Test
  void emptyScopeRulesMeanEverythingRequired() {
    var rules = new ApprovalRuleConfig(5_000L, 1_000_000L, null, null, "rules-v1", Set.of());
    var d = decider.decide(base().rules(rules).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.reasons()).contains(ApprovalReason.SCOPE_REQUIRES_APPROVAL);
  }

  // ---- REJECT 各分支 ----

  @Test
  void missingExportRequestPermissionRejects() {
    var d = decider.decide(base().exportRequestPermitted(false).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(d.reasons()).contains(ApprovalReason.PERMISSION_DENIED);
    assertThat(d.budget()).isNull();
  }

  @Test
  void fieldExportDeniedRejects() {
    var d = decider.decide(base().fieldProfile(FieldExportProfile.DENIED).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(d.reasons()).contains(ApprovalReason.FIELD_EXPORT_DENIED);
  }

  @Test
  void httpSourceWithoutCompletePaginationRejects() {
    var d =
        decider.decide(
            base().sourceHttp(true).completeHttpPagination(false).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(d.reasons()).contains(ApprovalReason.INCOMPLETE_HTTP_PAGINATION);
  }

  @Test
  void nonHttpSourceIsNotChargedWithHttpPagination() {
    // 非 HTTP 源即使 completeHttpPagination=false 也不得要求 HTTP 分页
    var d =
        decider.decide(
            base().sourceHttp(false).completeHttpPagination(false).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.NOT_REQUIRED);
  }

  @Test
  void jsonFormatIsExecutableAndNoLongerRejectedForCapability() {
    // JSON-WRITER R1：writer 落地后 JSON 可执行，F-9 不再产生 REJECT；能力仍由枚举真源导出。
    var d = decider.decide(base().format(ExportFormat.JSON).build());
    assertThat(ExportFormat.JSON.executable()).isTrue();
    assertThat(d.reasons()).doesNotContain(ApprovalReason.FORMAT_NOT_EXECUTABLE);
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.NOT_REQUIRED);
  }

  // ---- REJECT 优先于 REQUIRED ----

  @Test
  void rejectWinsOverRequiredWhenBothHit() {
    // 权限拒绝 + 未知规模 + 敏感 + 跨游戏：REJECT 优先，REQUIRED 原因不再上报
    var d =
        decider.decide(
            base()
                .exportRequestPermitted(false)
                .fieldProfile(FieldExportProfile.SENSITIVE_OR_MASKED)
                .rowsEstimate(SizeEstimate.unknown())
                .scopeCategory(ScopeCategory.CROSS_GAME)
                .build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(d.reasons()).containsExactly(ApprovalReason.PERMISSION_DENIED);
    assertThat(d.reasons())
        .doesNotContain(
            ApprovalReason.SIZE_UNKNOWN,
            ApprovalReason.SIZE_AT_OR_ABOVE_THRESHOLD,
            ApprovalReason.SENSITIVE_FIELDS,
            ApprovalReason.SCOPE_REQUIRES_APPROVAL);
    assertThat(d.budget()).isNull();
  }

  @Test
  void multipleRejectsAreAllReportedInHitOrder() {
    var d =
        decider.decide(
            base().exportRequestPermitted(false).fieldProfile(FieldExportProfile.DENIED).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(d.reasons())
        .containsExactly(
            ApprovalReason.PERMISSION_DENIED, ApprovalReason.FIELD_EXPORT_DENIED);
  }

  // ---- 预算结果随决策携带（REQUIRED/NOT_REQUIRED 同一冻结预算）----

  @Test
  void requiredCarriesSameNormalizedBudget() {
    var d =
        decider.decide(
            base().requestedMaxRows(20_000).rowsEstimate(SizeEstimate.exact(6_000)).build());
    assertThat(d.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(d.budget().rows()).isEqualTo(20_000);
    assertThat(d.budget().bytes()).isEqualTo(LIMITS_BYTES);
  }

  // ---- 不可变与稳定性 ----

  @Test
  void decisionIsImmutableAndStableForSameInput() {
    var facts = base().build();
    var first = decider.decide(facts);
    var second = decider.decide(facts);
    assertThat(first).isEqualTo(second);
    assertThatThrownBy(() -> first.reasons().add(ApprovalReason.SIZE_UNKNOWN))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void laterConfigChangeCannotAlterObtainedDecision() {
    var facts = base().build();
    var decided = decider.decide(facts);
    assertThat(decided.kind()).isEqualTo(ApprovalDecision.Kind.NOT_REQUIRED);
    // 另建更严格配置重新判定是新决策；已得结果不随之扩大
    var stricter =
        new ApprovalFacts(
            facts.format(), facts.exportRequestPermitted(), facts.fieldProfile(),
            facts.sourceHttp(), facts.completeHttpPagination(), facts.scopeCategory(),
            facts.rowsEstimate(), facts.bytesEstimate(),
            facts.requestedMaxRows(), facts.requestedMaxBytes(),
            facts.currentExecutionLimitsRows(), facts.currentExecutionLimitsBytes(),
            new ApprovalRuleConfig(1L, 1L, null, null, "rules-v2", Set.of()));
    var rejudged = decider.decide(stricter);
    assertThat(rejudged.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(decided.kind()).isEqualTo(ApprovalDecision.Kind.NOT_REQUIRED);
    assertThat(decided.budget()).isEqualTo(new ApprovalBudget(LIMITS_ROWS, LIMITS_BYTES));
  }
}
