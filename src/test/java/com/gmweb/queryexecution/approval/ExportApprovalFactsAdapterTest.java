package com.gmweb.queryexecution.approval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.queryexecution.ExecutionLimits;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 服务端事实适配边界定向测试（H20-EXPORT-APPROVAL-FACTS-ADAPTER / R1、R2）。
 *
 * <p>覆盖：完整可信事实双模型适配与逐槽位对照；任一必需事实缺失（权限来源/
 * 字段策略/规则版本/范围/格式/分页/执行上限/估计输入）构造即拒绝，无缺省
 * 放行；事实级失败（无许可/字段拒绝/格式不可执行/HTTP 无完整分页）由已接受
 * 判定器 REJECT；敏感与脱敏 REQUIRED；UNKNOWN 保守 REQUIRED；定义 limit
 * 不得冒充总量；负值请求拒绝；预算归一化拒绝以 Rejected 返回；输入集合
 * 防御复制与适配期间源对象变化不影响已构造快照（指纹不变）。
 *
 * <p>R2（H20-FACTS-ADAPTER-HTTP-AGGREGATION-01）：sourceHttp 显式传入估计器；
 * HTTP 聚合（空分组/有分组、completeHttpPagination=true）行估计一律 UNKNOWN，
 * 不得 EXACT/UPPER_BOUND，不静默借用任何 Bounds；HTTP 无完整分页仍由判定器
 * REJECT（INCOMPLETE_HTTP_PAGINATION）；HTTP 非聚合明细不被误拒；非 HTTP
 * 空分组 EXACT(1) 保持；确定性、防御复制与预算归一化不变。
 */
class ExportApprovalFactsAdapterTest {

  private static final ExecutionLimits LIMITS =
      new ExecutionLimits(100_000L, 50_000_000L, 1_000_000L, 86_400L);
  private static final ApprovalRuleConfig RULES =
      new ApprovalRuleConfig(1_000L, 10_000_000L, 100_000L, 50_000_000L,
          "rules-v1", Set.of(ScopeCategory.SELF_SINGLE_GAME));
  private static final List<Field> METADATA = List.of(
      new Field("id", ValueType.INTEGER, true),
      new Field("name", ValueType.STRING, true),
      new Field("amount", ValueType.DECIMAL, true),
      new Field("region", ValueType.STRING, true));

  /** 测试样本槽位（仅测试内部组装用；生产边界无 Builder/缺省）。 */
  private static final class Args {
    long tenantId = 101L;
    String owner = "owner-a";
    Long scheduleId = null;
    long questionId = 11L;
    long questionVersion = 3L;
    String requestKey = "export-request-key-0001";
    Spec spec;
    List<Field> metadata;
    boolean permitted = true;
    FieldExportProfile profile = FieldExportProfile.CLEAN;
    String policyStamp = "policy-stamp-1";
    ScopeCategory scope = ScopeCategory.SELF_SINGLE_GAME;
    boolean sourceHttp = false;
    boolean completeHttpPagination = false;
    ExportFormat format = ExportFormat.CSV;
    long requestedMaxRows = 0L;
    long requestedMaxBytes = 0L;
    ExecutionLimits limits = LIMITS;
    ApprovalRuleConfig rules = RULES;
    ExportSizeEstimator.Bounds bounds = ExportSizeEstimator.noBounds();

    Args(Spec spec) {
      this.spec = spec;
      this.metadata = METADATA;
    }

    ExportApprovalFactsAdapter.Request build() {
      return new ExportApprovalFactsAdapter.Request(tenantId, owner, scheduleId,
          questionId, questionVersion, requestKey, spec, metadata, permitted, profile,
          policyStamp, scope, sourceHttp, completeHttpPagination, format,
          requestedMaxRows, requestedMaxBytes, limits, rules, bounds);
    }

    /** 单槽位变体（拷贝后修改，不共享可变状态；spec 可整体替换）。 */
    Args with(java.util.function.Consumer<Args> mutator) {
      Args copy = new Args(spec);
      copy.tenantId = tenantId;
      copy.owner = owner;
      copy.scheduleId = scheduleId;
      copy.questionId = questionId;
      copy.questionVersion = questionVersion;
      copy.requestKey = requestKey;
      copy.metadata = metadata;
      copy.permitted = permitted;
      copy.profile = profile;
      copy.policyStamp = policyStamp;
      copy.scope = scope;
      copy.sourceHttp = sourceHttp;
      copy.completeHttpPagination = completeHttpPagination;
      copy.format = format;
      copy.requestedMaxRows = requestedMaxRows;
      copy.requestedMaxBytes = requestedMaxBytes;
      copy.limits = limits;
      copy.rules = rules;
      copy.bounds = bounds;
      mutator.accept(copy);
      return copy;
    }
  }

  // ---- 真实 Spec 样本 ----

  private static Spec detailSpec(int limit, boolean mutable) {
    return new Spec(
        41L,
        new PreviewRequest(new Context(7L, "cn-north", null, 3L),
            mutable ? new ArrayList<>(List.of("id", "name")) : List.of("id", "name"),
            mutable ? new ArrayList<>(List.of(new Filter("id", Operator.EQ, 101))) : List.of(new Filter("id", Operator.EQ, 101)),
            mutable ? new ArrayList<>(List.of(new Sort("id", true))) : List.of(new Sort("id", true)),
            limit, null),
        new ExecutionStamp(41L, 2L, 3L, 4L,
            mutable ? new LinkedHashMap<>(Map.of("dataset", 1L)) : Map.of("dataset", 1L)));
  }

  private static Spec aggregationSpec(List<String> groups) {
    return new Spec(
        41L,
        new PreviewRequest(new Context(7L, "cn-north", null, 3L),
            List.of("region"), List.of(), List.of(), 50,
            new Aggregation(groups,
                List.of(new Aggregation.Metric(Aggregation.Operation.SUM, "amount")))),
        new ExecutionStamp(41L, 2L, 3L, 4L, Map.of("dataset", 1L)));
  }

  // ---- 完整可信事实：双模型逐槽位对照 ----

  @Test
  void completeTrustedFactsAdaptToBothModels() {
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted)
        ExportApprovalFactsAdapter.adapt(new Args(detailSpec(50, false)).build());

    ApprovalFacts facts = adapted.facts();
    assertThat(facts.format()).isEqualTo(ExportFormat.CSV);
    assertThat(facts.exportRequestPermitted()).isTrue();
    assertThat(facts.fieldProfile()).isEqualTo(FieldExportProfile.CLEAN);
    assertThat(facts.sourceHttp()).isFalse();
    assertThat(facts.completeHttpPagination()).isFalse();
    assertThat(facts.scopeCategory()).isEqualTo(ScopeCategory.SELF_SINGLE_GAME);
    assertThat(facts.rowsEstimate()).isEqualTo(SizeEstimate.unknown());
    assertThat(facts.bytesEstimate()).isEqualTo(SizeEstimate.unknown());
    assertThat(facts.requestedMaxRows()).isZero();
    assertThat(facts.requestedMaxBytes()).isZero();
    assertThat(facts.currentExecutionLimitsRows()).isEqualTo(100_000L);
    assertThat(facts.currentExecutionLimitsBytes()).isEqualTo(50_000_000L);
    assertThat(facts.rules()).isEqualTo(RULES);

    ApprovalFactSnapshot snapshot = adapted.snapshot();
    assertThat(snapshot.tenantId()).isEqualTo(101L);
    assertThat(snapshot.owner()).isEqualTo("owner-a");
    assertThat(snapshot.scheduleId()).isNull();
    assertThat(snapshot.questionId()).isEqualTo(11L);
    assertThat(snapshot.questionVersion()).isEqualTo(3L);
    assertThat(snapshot.datasetId()).isEqualTo(41L);
    assertThat(snapshot.policyStamp()).isEqualTo("policy-stamp-1");
    assertThat(snapshot.format()).isEqualTo(ExportFormat.CSV);
    assertThat(snapshot.requestKey()).isEqualTo("export-request-key-0001");
    assertThat(snapshot.rulesVersion()).isEqualTo("rules-v1");
    assertThat(snapshot.budget()).isEqualTo(new ApprovalBudget(100_000L, 50_000_000L));
    // F-5 与已验收工厂独立构造结果一致（不复制第二套规范化）。
    assertThat(snapshot.query())
        .isEqualTo(ApprovalQuerySnapshotFactory.create(detailSpec(50, false), METADATA));
  }

  @Test
  void adaptedInputsConsumableByAcceptedModels() {
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted)
        ExportApprovalFactsAdapter.adapt(new Args(detailSpec(50, false)).build());
    var calculator = new ApprovalFingerprintCalculator();
    String fingerprint = calculator.fingerprint(adapted.snapshot());
    assertThat(fingerprint).isNotBlank();
    assertThat(calculator.fingerprint(adapted.snapshot())).isEqualTo(fingerprint);
    // 可追溯性不变量：判定预算与快照 F-8 预算同算法同输入，必然一致。
    var decision = new ExportApprovalDecider().decide(adapted.facts());
    assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(decision.budget()).isEqualTo(adapted.snapshot().budget());
  }

  @Test
  void scheduleIdentityMappedWhenPresent() {
    Args args = new Args(detailSpec(50, false));
    args.scheduleId = 77L;
    args.scope = ScopeCategory.SCHEDULED_ON_BEHALF;
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted) ExportApprovalFactsAdapter.adapt(args.build());
    assertThat(adapted.snapshot().scheduleId()).isEqualTo(77L);
  }

  // ---- 估计输入映射（EXACT / 合法 UPPER_BOUND / UNKNOWN） ----

  @Test
  void grouplessAggregationAdaptsToExactRowsEstimate() {
    Args args = new Args(aggregationSpec(List.of()));
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted) ExportApprovalFactsAdapter.adapt(args.build());
    assertThat(adapted.facts().rowsEstimate()).isEqualTo(SizeEstimate.exact(1));
    assertThat(adapted.facts().bytesEstimate()).isEqualTo(SizeEstimate.unknown());
  }

  @Test
  void boundedGroupedAggregationAdaptsToUpperBound() {
    Args args = new Args(aggregationSpec(List.of("region")));
    args.bounds = new ExportSizeEstimator.Bounds(120L, null);
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted) ExportApprovalFactsAdapter.adapt(args.build());
    assertThat(adapted.facts().rowsEstimate()).isEqualTo(SizeEstimate.upperBound(120L));
  }

  @Test
  void detailLimitNeverBecomesTotalEstimateAndUnknownStaysRequired() {
    // 首屏/当前页反例：定义 limit=50/1 均不得升级为总量估计；UNKNOWN 必须保守 REQUIRED。
    for (int limit : new int[] {50, 1, 200}) {
      var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted)
          ExportApprovalFactsAdapter.adapt(new Args(detailSpec(limit, false)).build());
      assertThat(adapted.facts().rowsEstimate()).isEqualTo(SizeEstimate.unknown());
      var decision = new ExportApprovalDecider().decide(adapted.facts());
      assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
      assertThat(decision.reasons()).contains(ApprovalReason.SIZE_UNKNOWN);
    }
  }

  @Test
  void unknownBytesKeepsBestCaseRequired() {
    // 行 EXACT(1)、免审范围、干净字段、合法许可：字节恒 UNKNOWN 仍 REQUIRED。
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted)
        ExportApprovalFactsAdapter.adapt(new Args(aggregationSpec(List.of())).build());
    var decision = new ExportApprovalDecider().decide(adapted.facts());
    assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(decision.reasons()).contains(ApprovalReason.SIZE_UNKNOWN);
  }

  // ---- R2：HTTP 聚合估计边界（H20-FACTS-ADAPTER-HTTP-AGGREGATION-01） ----

  @Test
  void httpGrouplessAggregationAdaptsToUnknownNotExact() {
    // 反例核心：sourceHttp=true、completeHttpPagination=true、空分组聚合
    // 不得得到 EXACT(1)（那是数据库源 SQL 全集聚合的结构确定性）。
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted)
        ExportApprovalFactsAdapter.adapt(new Args(aggregationSpec(List.of())).with(a -> {
          a.sourceHttp = true;
          a.completeHttpPagination = true;
        }).build());
    assertThat(adapted.facts().rowsEstimate())
        .isNotInstanceOf(SizeEstimate.Known.class)
        .isEqualTo(SizeEstimate.unknown());
    assertThat(adapted.facts().bytesEstimate()).isEqualTo(SizeEstimate.unknown());
    // 适配事实可被已接受判定器消费且保守 REQUIRED（SIZE_UNKNOWN），不缺省放行。
    var decision = new ExportApprovalDecider().decide(adapted.facts());
    assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(decision.reasons()).contains(ApprovalReason.SIZE_UNKNOWN);
  }

  @Test
  void httpGroupedAggregationNeverBorrowsBoundsForUpperBound() {
    // 有分组聚合 + sourceHttp=true + completeHttpPagination=true：即使同时提供
    // 分组基数上界与固定 TOP-N，也不得得到 UPPER_BOUND 放行估计（不静默借用）。
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted)
        ExportApprovalFactsAdapter.adapt(new Args(aggregationSpec(List.of("region"))).with(a -> {
          a.sourceHttp = true;
          a.completeHttpPagination = true;
          a.bounds = new ExportSizeEstimator.Bounds(120L, 500L);
        }).build());
    assertThat(adapted.facts().rowsEstimate())
        .isNotInstanceOf(SizeEstimate.Known.class)
        .isEqualTo(SizeEstimate.unknown());
    var decision = new ExportApprovalDecider().decide(adapted.facts());
    assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(decision.reasons()).contains(ApprovalReason.SIZE_UNKNOWN);
  }

  @Test
  void httpAggregationWithoutCompletePaginationStillRejectedByDecider() {
    // 估计修复不替换权限/分页绕过：sourceHttp=true、completeHttpPagination=false
    // 仍由既有判定器给 INCOMPLETE_HTTP_PAGINATION REJECT（聚合同时保守 UNKNOWN）。
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted)
        ExportApprovalFactsAdapter.adapt(new Args(aggregationSpec(List.of())).with(a -> {
          a.sourceHttp = true;
          a.completeHttpPagination = false;
        }).build());
    assertThat(adapted.facts().rowsEstimate()).isEqualTo(SizeEstimate.unknown());
    var decision = new ExportApprovalDecider().decide(adapted.facts());
    assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(decision.reasons()).contains(ApprovalReason.INCOMPLETE_HTTP_PAGINATION);
  }

  @Test
  void httpDetailReadIsNotMisrejectedByAggregationFix() {
    // HTTP 非聚合明细不因本修复被误拒；preview limit 仍不得升级为总量。
    var unbounded = (ExportApprovalFactsAdapter.Outcome.Adapted)
        ExportApprovalFactsAdapter.adapt(new Args(detailSpec(50, false)).with(a -> {
          a.sourceHttp = true;
          a.completeHttpPagination = true;
        }).build());
    assertThat(unbounded.facts().rowsEstimate()).isEqualTo(SizeEstimate.unknown());
    assertThat(unbounded.facts().sourceHttp()).isTrue();
    var unboundedDecision = new ExportApprovalDecider().decide(unbounded.facts());
    assertThat(unboundedDecision.kind()).isNotEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(unboundedDecision.reasons()).doesNotContain(ApprovalReason.INCOMPLETE_HTTP_PAGINATION);

    // 明细固定 TOP-N 事实照常消费：UPPER_BOUND(200) 不因 sourceHttp=true 丢失。
    var topN = (ExportApprovalFactsAdapter.Outcome.Adapted)
        ExportApprovalFactsAdapter.adapt(new Args(detailSpec(1, false)).with(a -> {
          a.sourceHttp = true;
          a.completeHttpPagination = true;
          a.bounds = new ExportSizeEstimator.Bounds(null, 200L);
        }).build());
    assertThat(topN.facts().rowsEstimate()).isEqualTo(SizeEstimate.upperBound(200L));
    assertThat(new ExportApprovalDecider().decide(topN.facts()).kind())
        .isNotEqualTo(ApprovalDecision.Kind.REJECT);
  }

  @Test
  void httpAggregationAdaptStaysDeterministicWithBudgetUnchanged() {
    // 同一输入确定性：两次适配估计/快照/预算一致；预算归一化结果与
    // 非 HTTP 同输入完全相同（100_000/50_000_000），本修复不触碰归一化。
    Args httpArgs = new Args(aggregationSpec(List.of())).with(a -> {
      a.sourceHttp = true;
      a.completeHttpPagination = true;
    });
    var first = (ExportApprovalFactsAdapter.Outcome.Adapted)
        ExportApprovalFactsAdapter.adapt(httpArgs.build());
    var second = (ExportApprovalFactsAdapter.Outcome.Adapted)
        ExportApprovalFactsAdapter.adapt(httpArgs.build());
    assertThat(first.facts().rowsEstimate()).isEqualTo(second.facts().rowsEstimate());
    assertThat(first.snapshot()).isEqualTo(second.snapshot());
    assertThat(first.snapshot().budget()).isEqualTo(new ApprovalBudget(100_000L, 50_000_000L));
    assertThat(new ApprovalFingerprintCalculator().fingerprint(first.snapshot()))
        .isEqualTo(new ApprovalFingerprintCalculator().fingerprint(second.snapshot()));
  }

  // ---- 缺失任一必需事实：构造即拒绝，无缺省放行 ----

  @Test
  void missingIdentityFactsAreRejected() {
    Args base = new Args(detailSpec(50, false));
    assertThatThrownBy(() -> base.with(a -> a.owner = null).build())
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> base.with(a -> a.owner = "  ").build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> base.with(a -> a.requestKey = null).build())
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> base.with(a -> a.requestKey = "").build())
        .isInstanceOf(IllegalArgumentException.class);
    // 孤立代理项受控拒绝（复用已接受严格 UTF-8 编码器）。
    assertThatThrownBy(() -> base.with(a -> a.owner = "own\uD800er").build())
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void missingPolicyStampIsRejected() {
    Args base = new Args(detailSpec(50, false));
    assertThatThrownBy(() -> base.with(a -> a.policyStamp = null).build())
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> base.with(a -> a.policyStamp = " ").build())
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void missingServerFactObjectsAreRejected() {
    Args base = new Args(detailSpec(50, false));
    assertThatThrownBy(() -> base.with(a -> a.spec = null).build())
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> base.with(a -> a.metadata = null).build())
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> base.with(a -> a.profile = null).build())
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> base.with(a -> a.scope = null).build())
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> base.with(a -> a.format = null).build())
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> base.with(a -> a.limits = null).build())
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> base.with(a -> a.rules = null).build())
        .isInstanceOf(NullPointerException.class);
    // 估计输入必须显式给出（未提供上界用 Bounds(null,null)）。
    assertThatThrownBy(() -> base.with(a -> a.bounds = null).build())
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void negativeRequestedBudgetsAreRejected() {
    Args base = new Args(detailSpec(50, false));
    assertThatThrownBy(() -> base.with(a -> a.requestedMaxRows = -1L).build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> base.with(a -> a.requestedMaxBytes = -5L).build())
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void blankRulesVersionIsRejectedByRulesModel() {
    assertThatThrownBy(() -> new ApprovalRuleConfig(
        1_000L, 10_000_000L, 100_000L, 50_000_000L, "  ", Set.of()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void malformedQuerySnapshotIsRejectedAtAdapt() {
    Spec inconsistent = new Spec(
        42L,
        new PreviewRequest(new Context(7L, "cn-north", null, 3L),
            List.of("id", "name"), List.of(), List.of(), 50, null),
        new ExecutionStamp(41L, 2L, 3L, 4L, Map.of("dataset", 1L)));
    assertThatThrownBy(() -> ExportApprovalFactsAdapter.adapt(new Args(inconsistent).build()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ---- 事实级失败：显式给出后由已接受判定器 REJECT ----

  @Test
  void missingPermissionFactRejects() {
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted) ExportApprovalFactsAdapter.adapt(
        new Args(detailSpec(50, false)).with(a -> a.permitted = false).build());
    var decision = new ExportApprovalDecider().decide(adapted.facts());
    assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(decision.reasons()).contains(ApprovalReason.PERMISSION_DENIED);
  }

  @Test
  void deniedFieldProfileRejects() {
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted) ExportApprovalFactsAdapter.adapt(
        new Args(detailSpec(50, false)).with(a -> a.profile = FieldExportProfile.DENIED).build());
    var decision = new ExportApprovalDecider().decide(adapted.facts());
    assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(decision.reasons()).contains(ApprovalReason.FIELD_EXPORT_DENIED);
  }

  @Test
  void jsonFormatIsExecutableAndDoesNotRejectForFormat() {
    // JSON-WRITER R1：writer 落地后 F-9 对 JSON 为 true，格式能力不再产生 REJECT。
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted) ExportApprovalFactsAdapter.adapt(
        new Args(detailSpec(50, false)).with(a -> a.format = ExportFormat.JSON).build());
    assertThat(adapted.facts().format().executable()).isTrue();
    var decision = new ExportApprovalDecider().decide(adapted.facts());
    assertThat(decision.reasons()).doesNotContain(ApprovalReason.FORMAT_NOT_EXECUTABLE);
  }

  @Test
  void httpSourceWithoutCompletePaginationRejectsAndNonHttpIsNotPunished() {
    var http = (ExportApprovalFactsAdapter.Outcome.Adapted) ExportApprovalFactsAdapter.adapt(
        new Args(detailSpec(50, false)).with(a -> {
          a.sourceHttp = true;
          a.completeHttpPagination = false;
        }).build());
    var httpDecision = new ExportApprovalDecider().decide(http.facts());
    assertThat(httpDecision.kind()).isEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(httpDecision.reasons()).contains(ApprovalReason.INCOMPLETE_HTTP_PAGINATION);

    var db = (ExportApprovalFactsAdapter.Outcome.Adapted) ExportApprovalFactsAdapter.adapt(
        new Args(detailSpec(50, false)).build());
    assertThat(new ExportApprovalDecider().decide(db.facts()).reasons())
        .doesNotContain(ApprovalReason.INCOMPLETE_HTTP_PAGINATION);
  }

  // ---- 敏感字段与脱敏 ----

  @Test
  void sensitiveOrMaskedProfileRequiresApproval() {
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted) ExportApprovalFactsAdapter.adapt(
        new Args(detailSpec(50, false)).with(a -> a.profile = FieldExportProfile.SENSITIVE_OR_MASKED).build());
    var decision = new ExportApprovalDecider().decide(adapted.facts());
    assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(decision.reasons()).contains(ApprovalReason.SENSITIVE_FIELDS);
  }

  // ---- 预算归一化拒绝：无冻结预算即无快照 ----

  @Test
  void requestAboveHardCeilingIsRejectedOutcome() {
    var outcome = ExportApprovalFactsAdapter.adapt(
        new Args(detailSpec(50, false)).with(a -> a.requestedMaxRows = 200_000L).build());
    assertThat(outcome).isEqualTo(
        new ExportApprovalFactsAdapter.Outcome.Rejected(ApprovalReason.REQUEST_EXCEEDS_HARD_CEILING));
  }

  @Test
  void budgetBelowMinimumIsRejectedOutcome() {
    var outcome = ExportApprovalFactsAdapter.adapt(
        new Args(detailSpec(50, false)).with(a -> a.requestedMaxBytes = 1_000L).build());
    assertThat(outcome).isEqualTo(
        new ExportApprovalFactsAdapter.Outcome.Rejected(ApprovalReason.BUDGET_BELOW_MINIMUM));
  }

  // ---- 防御复制与适配期间源对象变化 ----

  @Test
  void metadataListIsDefensivelyCopied() {
    List<Field> mutable = new ArrayList<>(METADATA);
    Args args = new Args(detailSpec(50, false));
    args.metadata = mutable;
    ExportApprovalFactsAdapter.Request request = args.build();
    mutable.clear();
    mutable.add(new Field("injected", ValueType.STRING, true));
    // Request 持有防御副本：源集合事后变化不影响事实输入。
    assertThat(request.metadata()).hasSize(4);
    assertThatThrownBy(() -> request.metadata().add(new Field("x", ValueType.STRING, true)))
        .isInstanceOf(UnsupportedOperationException.class);
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted) ExportApprovalFactsAdapter.adapt(request);
    assertThat(adapted.snapshot().query().fields()).containsExactly("id", "name");
  }

  @Test
  void sourceMutationsAfterAdaptDoNotAffectSnapshotOrFingerprint() {
    Spec spec = detailSpec(50, true);
    List<Field> mutableMetadata = new ArrayList<>(METADATA);
    Args args = new Args(spec);
    args.metadata = mutableMetadata;
    var adapted = (ExportApprovalFactsAdapter.Outcome.Adapted) ExportApprovalFactsAdapter.adapt(args.build());
    String fingerprint = new ApprovalFingerprintCalculator().fingerprint(adapted.snapshot());

    // 适配后源对象变化：Spec 内部容器、metadata 源列表均不影响已构造快照。
    spec.definition().fields().add("amount");
    spec.definition().filters().add(new Filter("name", Operator.EQ, "x"));
    spec.stamp().versions().put("dataset", 99L);
    mutableMetadata.clear();

    ApprovalFactSnapshot.CanonicalQuery expected =
        ApprovalQuerySnapshotFactory.create(detailSpec(50, false), METADATA);
    assertThat(adapted.snapshot().query()).isEqualTo(expected);
    assertThat(new ApprovalFingerprintCalculator().fingerprint(adapted.snapshot())).isEqualTo(fingerprint);
    assertThat(adapted.facts().rowsEstimate()).isEqualTo(SizeEstimate.unknown());
  }
}
