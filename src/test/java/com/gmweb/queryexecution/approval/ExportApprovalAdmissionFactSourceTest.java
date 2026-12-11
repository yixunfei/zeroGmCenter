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
import com.gmweb.queryexecution.approval.ExportApprovalAdmissionFactSource.Rejection;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * 受理事实装配边界定向测试（H20-EXPORT-APPROVAL-ADMISSION-FACT-SOURCE / R1）。
 *
 * <p>覆盖：完整已验证调用方事实逐槽映射为 Request 并经已验收适配器产出
 * POLICY/FINGERPRINT 双模型逐槽对照（含计划身份与可追溯预算不变量）；任一
 * 必需来源缺失/空白/被省略均受控拒绝，无缺省放行；版本（声明≠题面）与范围
 * （题面 datasetId≠Spec、计划身份与范围分类矛盾）及非 HTTP 源声称完整分页的
 * 事实错配拒绝；sourceHttp/completeHttpPagination 省略即拒绝且原样透传不被
 * 改写；HTTP 聚合仍由现有估计器保守 UNKNOWN；metadata/Spec 来源容器装配后
 * 变化不影响已构造 Request（指纹不变）；preview limit 与页计数不能成为总量
 * 上界（上界只能显式给出）；规则配置缺失不伪造缺省（P-1..P-7 未确认不造生产
 * 默认值）；负值请求上限快速失败不静默截断；装配确定性。
 *
 * <p>R2（H20-ADMISSION-FACT-SOURCE-NESTED-MISSING-01）：Spec 嵌套必需结构
 * 缺失（definition/stamp/context、fields/filters/sort 容器与条目、
 * versions 容器与键值、aggregation.groups/metrics 容器与条目及内部必需值）
 * 在返回 Assembled 前统一受控拒绝为 {@code SPEC_STRUCTURE_MISSING}，不以
 * NullPointerException/IllegalArgumentException 表达缺失，也不静默装配
 * 不完整 Request；合法无聚合、空 filters/sort、空分组、显式空 versions
 * 仍可装配；受控消息只含类别不含子字段名或输入值。
 *
 * <p>R3（H20-ADMISSION-FACT-SOURCE-NESTED-MISSING-01 补齐）：fields 中
 * null 以外的空白字段名、非 COUNT_ROWS 指标（SUM/AVG/MIN/MAX/COUNT_DISTINCT）
 * 的 null/空白 {@code field} 在返回 Assembled 前统一受控拒绝为
 * {@code SPEC_STRUCTURE_MISSING}——D02 只拒绝 null 条目/缺操作，这些输入
 * 会先 Assembled 再在下游 {@code encodeQuery/encodeAggregation} 的
 * {@code requireText} 抛未分类 IllegalArgumentException；COUNT_ROWS 的
 * null/空串/空白 {@code field} 保持合法既有语义仍可装配，其非空白
 * {@code field} 的下游既有异常契约不回退。
 */
class ExportApprovalAdmissionFactSourceTest {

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
  private static final class Facts {
    Long tenantId = 101L;
    String owner = "owner-a";
    Long scheduleId = null;
    long declaredQuestionVersion = 3L;
    ExportApprovalAdmissionFactSource.CallerFacts.QuestionFacts question =
        new ExportApprovalAdmissionFactSource.CallerFacts.QuestionFacts(11L, 3L, 41L);
    String requestKey = "export-request-key-0001";
    Spec spec;
    List<Field> metadata = METADATA;
    Boolean permitted = true;
    FieldExportProfile profile = FieldExportProfile.CLEAN;
    String policyStamp = "policy-stamp-1";
    ScopeCategory scope = ScopeCategory.SELF_SINGLE_GAME;
    Boolean sourceHttp = false;
    Boolean completeHttpPagination = false;
    ExportFormat format = ExportFormat.CSV;
    long requestedMaxRows = 0L;
    long requestedMaxBytes = 0L;
    ExecutionLimits limits = LIMITS;
    ApprovalRuleConfig rules = RULES;
    ExportSizeEstimator.Bounds bounds = ExportSizeEstimator.noBounds();

    Facts(Spec spec) {
      this.spec = spec;
    }

    ExportApprovalAdmissionFactSource.CallerFacts build() {
      return new ExportApprovalAdmissionFactSource.CallerFacts(
          tenantId, owner, scheduleId, declaredQuestionVersion, question, requestKey,
          spec, metadata, permitted, profile, policyStamp, scope, sourceHttp,
          completeHttpPagination, format, requestedMaxRows, requestedMaxBytes,
          limits, rules, bounds);
    }

    /** 单槽位变体（拷贝后修改，不共享可变状态；spec 可整体替换）。 */
    Facts with(Consumer<Facts> mutator) {
      Facts copy = new Facts(spec);
      copy.tenantId = tenantId;
      copy.owner = owner;
      copy.scheduleId = scheduleId;
      copy.declaredQuestionVersion = declaredQuestionVersion;
      copy.question = question;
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

  private static ExportApprovalAdmissionFactSource.Outcome.Assembled ok(Facts facts) {
    var outcome = ExportApprovalAdmissionFactSource.assemble(facts.build());
    assertThat(outcome).isInstanceOf(ExportApprovalAdmissionFactSource.Outcome.Assembled.class);
    return (ExportApprovalAdmissionFactSource.Outcome.Assembled) outcome;
  }

  private static void assertRejected(Facts facts,
      ExportApprovalAdmissionFactSource.Rejection expected) {
    var outcome = ExportApprovalAdmissionFactSource.assemble(facts.build());
    assertThat(outcome)
        .isInstanceOf(ExportApprovalAdmissionFactSource.Outcome.Rejected.class);
    assertThat(((ExportApprovalAdmissionFactSource.Outcome.Rejected) outcome).reason())
        .isEqualTo(expected);
  }

  private static ExportApprovalFactsAdapter.Outcome.Adapted adaptOk(
      ExportApprovalFactsAdapter.Request request) {
    return (ExportApprovalFactsAdapter.Outcome.Adapted)
        ExportApprovalFactsAdapter.adapt(request);
  }

  // ---- 真实 Spec 样本 ----

  private static Spec detailSpec(int limit, boolean mutable) {
    return new Spec(
        41L,
        new PreviewRequest(new Context(7L, "cn-north", null, 3L),
            mutable ? new ArrayList<>(List.of("id", "name")) : List.of("id", "name"),
            mutable ? new ArrayList<>(List.of(new Filter("id", Operator.EQ, 101)))
                : List.of(new Filter("id", Operator.EQ, 101)),
            mutable ? new ArrayList<>(List.of(new Sort("id", true)))
                : List.of(new Sort("id", true)),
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

  // ---- 嵌套结构样本构造（NESTED-MISSING-01：无校验 record 直接构造缺失状态） ----

  private static final Context NESTED_CTX = new Context(7L, "cn-north", null, 3L);

  private static Spec nestedSpec(PreviewRequest definition, ExecutionStamp stamp) {
    return new Spec(41L, definition, stamp);
  }

  private static PreviewRequest nestedDefinition(Context context, List<String> fields,
      List<Filter> filters, List<Sort> sort, Aggregation aggregation) {
    return new PreviewRequest(context, fields, filters, sort, 50, aggregation);
  }

  private static ExecutionStamp nestedStamp(Map<String, Long> versions) {
    return new ExecutionStamp(41L, 2L, 3L, 4L, versions);
  }

  // ---- 完整事实逐槽映射 ----

  @Test
  void completeVerifiedFactsAssembleAndAdaptSlotBySlot() {
    var assembled = ok(new Facts(detailSpec(50, false)));
    ExportApprovalFactsAdapter.Request request = assembled.request();

    // Request 逐槽位：全部显式来自调用方事实，无推导无缺省。
    assertThat(request.tenantId()).isEqualTo(101L);
    assertThat(request.owner()).isEqualTo("owner-a");
    assertThat(request.scheduleId()).isNull();
    assertThat(request.questionId()).isEqualTo(11L);
    // F-3 查询版本事实取题面服务端值，不是请求声明值。
    assertThat(request.questionVersion()).isEqualTo(3L);
    assertThat(request.requestKey()).isEqualTo("export-request-key-0001");
    assertThat(request.spec().datasetId()).isEqualTo(41L);
    assertThat(request.metadata()).containsExactlyElementsOf(METADATA);
    assertThat(request.exportRequestPermitted()).isTrue();
    assertThat(request.fieldProfile()).isEqualTo(FieldExportProfile.CLEAN);
    assertThat(request.policyStamp()).isEqualTo("policy-stamp-1");
    assertThat(request.scopeCategory()).isEqualTo(ScopeCategory.SELF_SINGLE_GAME);
    assertThat(request.sourceHttp()).isFalse();
    assertThat(request.completeHttpPagination()).isFalse();
    assertThat(request.format()).isEqualTo(ExportFormat.CSV);
    assertThat(request.requestedMaxRows()).isZero();
    assertThat(request.requestedMaxBytes()).isZero();
    assertThat(request.currentExecutionLimits()).isEqualTo(LIMITS);
    assertThat(request.rules()).isEqualTo(RULES);
    assertThat(request.sizeBounds()).isEqualTo(ExportSizeEstimator.noBounds());

    // 经已验收适配器产出双模型，逐槽对照（POLICY + FINGERPRINT）。
    var adapted = adaptOk(request);
    ApprovalFacts facts = adapted.facts();
    assertThat(facts.format()).isEqualTo(ExportFormat.CSV);
    assertThat(facts.exportRequestPermitted()).isTrue();
    assertThat(facts.fieldProfile()).isEqualTo(FieldExportProfile.CLEAN);
    assertThat(facts.sourceHttp()).isFalse();
    assertThat(facts.completeHttpPagination()).isFalse();
    assertThat(facts.scopeCategory()).isEqualTo(ScopeCategory.SELF_SINGLE_GAME);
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

    // 可消费性与可追溯不变量：判定预算与快照 F-8 预算同算法同输入。
    var decision = new ExportApprovalDecider().decide(facts);
    assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(decision.budget()).isEqualTo(snapshot.budget());
    var calculator = new ApprovalFingerprintCalculator();
    assertThat(calculator.fingerprint(snapshot)).isEqualTo(calculator.fingerprint(snapshot));
  }

  @Test
  void scheduledIdentityAssemblesWithOnBehalfScope() {
    var assembled = ok(new Facts(detailSpec(50, false)).with(f -> {
      f.scheduleId = 77L;
      f.scope = ScopeCategory.SCHEDULED_ON_BEHALF;
    }));
    var adapted = adaptOk(assembled.request());
    assertThat(adapted.snapshot().scheduleId()).isEqualTo(77L);
    assertThat(adapted.facts().scopeCategory()).isEqualTo(ScopeCategory.SCHEDULED_ON_BEHALF);
  }

  @Test
  void assemblyIsDeterministicForSameFacts() {
    Facts facts = new Facts(detailSpec(50, false));
    assertThat(ok(facts).request()).isEqualTo(ok(facts).request());
  }

  // ---- 任一必需来源缺失/空白：受控拒绝，无缺省放行 ----

  @Test
  void missingRequiredSourcesAreRejectedSlotBySlot() {
    Facts base = new Facts(detailSpec(50, false));
    assertRejected(base.with(f -> f.tenantId = null), Rejection.TENANT_MISSING);
  }

  // ---- 显式拒绝枚举逐项（缺失/空白/被省略） ----

  @Test
  void blankOwnerAndRequestKeyAreRejected() {
    Facts base = new Facts(detailSpec(50, false));
    assertRejected(base.with(f -> f.owner = null), Rejection.OWNER_MISSING);
    assertRejected(base.with(f -> f.owner = "  "), Rejection.OWNER_MISSING);
    assertRejected(base.with(f -> f.requestKey = null), Rejection.REQUEST_KEY_MISSING);
    assertRejected(base.with(f -> f.requestKey = ""), Rejection.REQUEST_KEY_MISSING);
  }

  @Test
  void missingStructuralSourcesAreRejected() {
    Facts base = new Facts(detailSpec(50, false));
    assertRejected(base.with(f -> f.question = null), Rejection.QUESTION_FACTS_MISSING);
    assertRejected(base.with(f -> f.spec = null), Rejection.SPEC_MISSING);
    assertRejected(base.with(f -> f.metadata = null), Rejection.METADATA_MISSING);
    List<Field> withNullEntry = new ArrayList<>(METADATA);
    withNullEntry.add(null);
    assertRejected(base.with(f -> f.metadata = withNullEntry), Rejection.METADATA_MISSING);
    assertRejected(base.with(f -> f.profile = null), Rejection.FIELD_PROFILE_MISSING);
    assertRejected(base.with(f -> f.policyStamp = null), Rejection.POLICY_STAMP_MISSING);
    assertRejected(base.with(f -> f.policyStamp = " "), Rejection.POLICY_STAMP_MISSING);
    assertRejected(base.with(f -> f.scope = null), Rejection.SCOPE_MISSING);
    assertRejected(base.with(f -> f.format = null), Rejection.FORMAT_MISSING);
    assertRejected(base.with(f -> f.limits = null), Rejection.LIMITS_MISSING);
  }

  @Test
  void textFactsWithLoneSurrogateFailFastBeforeAssembly() {
    // 复用已接受严格 UTF-8 纪律：孤立代理项快速失败（类别消息，不含原文）。
    Facts base = new Facts(detailSpec(50, false));
    assertThatThrownBy(() -> ExportApprovalAdmissionFactSource.assemble(
        base.with(f -> f.owner = "own\uD800er").build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ExportApprovalAdmissionFactSource.assemble(
        base.with(f -> f.requestKey = "key\uD800x").build()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ---- 布尔事实：省略即拒绝，显式值原样透传不被改写 ----

  @Test
  void omittedBooleanFactsAreRejectedNotDefaulted() {
    Facts base = new Facts(detailSpec(50, false));
    assertRejected(base.with(f -> f.permitted = null), Rejection.PERMISSION_FACT_OMITTED);
    assertRejected(base.with(f -> f.sourceHttp = null), Rejection.SOURCE_HTTP_OMITTED);
    assertRejected(base.with(f -> f.completeHttpPagination = null),
        Rejection.COMPLETE_HTTP_PAGINATION_OMITTED);
    // 拒绝消息为受控类别文案，可核对且不含输入值。
    assertThat(Rejection.SOURCE_HTTP_OMITTED.controlledMessage()).contains("必须显式给出");
    assertThat(Rejection.COMPLETE_HTTP_PAGINATION_OMITTED.controlledMessage())
        .contains("必须显式给出");
  }

  @Test
  void explicitBooleanFactsPassThroughUnchanged() {
    // true/true 与 false/false 两态均原样透传：装配不改写、不反转、不"纠正"。
    var http = ok(new Facts(detailSpec(50, false)).with(f -> {
      f.sourceHttp = true;
      f.completeHttpPagination = true;
    })).request();
    assertThat(http.sourceHttp()).isTrue();
    assertThat(http.completeHttpPagination()).isTrue();
    var adaptedHttp = adaptOk(http);
    assertThat(adaptedHttp.facts().sourceHttp()).isTrue();
    assertThat(adaptedHttp.facts().completeHttpPagination()).isTrue();

    var database = ok(new Facts(detailSpec(50, false))).request();
    assertThat(database.sourceHttp()).isFalse();
    assertThat(database.completeHttpPagination()).isFalse();
  }

  @Test
  void nonHttpSourceClaimingCompletePaginationIsFactMismatch() {
    // 非 HTTP 源声称具备完整 HTTP 分页协议：事实错配，拒绝装配（不改写为 false 放行）。
    assertRejected(new Facts(detailSpec(50, false)).with(f -> {
      f.sourceHttp = false;
      f.completeHttpPagination = true;
    }), Rejection.PAGINATION_FACT_MISMATCH);
  }

  @Test
  void httpSourceWithoutCompletePaginationIsLegalFactsDeciderRejects() {
    // HTTP 源缺失完整分页是合法事实状态（不是装配错配）：装配成功，由已接受
    // 判定器给 INCOMPLETE_HTTP_PAGINATION REJECT——装配不代行判定，也不把
    // completeHttpPagination 静默改写为 true 绕过判定。
    var request = ok(new Facts(detailSpec(50, false)).with(f -> {
      f.sourceHttp = true;
      f.completeHttpPagination = false;
    })).request();
    assertThat(request.completeHttpPagination()).isFalse();
    var decision = new ExportApprovalDecider().decide(adaptOk(request).facts());
    assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REJECT);
    assertThat(decision.reasons()).contains(ApprovalReason.INCOMPLETE_HTTP_PAGINATION);
  }

  // ---- 版本与范围一致性 ----

  @Test
  void declaredVersionMismatchWithQuestionViewIsRejected() {
    // 声明版本 ≠ 题面当前版本：拒绝装配；声明值绝不成为 F-3 事实。
    assertRejected(new Facts(detailSpec(50, false))
        .with(f -> f.declaredQuestionVersion = 2L), Rejection.QUESTION_VERSION_MISMATCH);
  }

  @Test
  void questionDatasetIdMismatchWithSpecIsRejected() {
    assertRejected(new Facts(detailSpec(50, false)).with(
        f -> f.question = new ExportApprovalAdmissionFactSource.CallerFacts.QuestionFacts(
            11L, 3L, 42L)), Rejection.DATASET_ID_MISMATCH);
  }

  @Test
  void scheduleIdentityAndScopeCategoryMustBeConsistent() {
    // 计划身份在场但范围非代发；无计划身份但声称代发：均为范围事实错配。
    assertRejected(new Facts(detailSpec(50, false)).with(f -> {
      f.scheduleId = 77L;
      f.scope = ScopeCategory.SELF_SINGLE_GAME;
    }), Rejection.SCOPE_IDENTITY_MISMATCH);
    assertRejected(new Facts(detailSpec(50, false)).with(f -> {
      f.scheduleId = null;
      f.scope = ScopeCategory.SCHEDULED_ON_BEHALF;
    }), Rejection.SCOPE_IDENTITY_MISMATCH);
  }

  // ---- HTTP 聚合仍由现有估计器保守 UNKNOWN（经新边界端到端保持） ----

  @Test
  void httpAggregationStaysConservativeUnknownThroughBoundary() {
    // sourceHttp=true 且聚合（空分组）：行估计一律 UNKNOWN，不得借任何 Bounds；
    // 同时提供两种上界也不被静默消费。
    var request = ok(new Facts(aggregationSpec(List.of())).with(f -> {
      f.sourceHttp = true;
      f.completeHttpPagination = true;
      f.bounds = new ExportSizeEstimator.Bounds(120L, 500L);
    })).request();
    var adapted = adaptOk(request);
    assertThat(adapted.facts().rowsEstimate())
        .isEqualTo(SizeEstimate.unknown())
        .isNotInstanceOf(SizeEstimate.Known.class);
    assertThat(adapted.facts().bytesEstimate()).isEqualTo(SizeEstimate.unknown());
    var decision = new ExportApprovalDecider().decide(adapted.facts());
    assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
    assertThat(decision.reasons()).contains(ApprovalReason.SIZE_UNKNOWN);
  }

  // ---- 防御复制：metadata/Spec 来源变化不影响已构造 Request ----

  @Test
  void sourceMutationsAfterAssembleDoNotAffectRequest() {
    List<Field> mutableMetadata = new ArrayList<>(METADATA);
    Facts facts = new Facts(detailSpec(50, true));
    facts.metadata = mutableMetadata;
    ExportApprovalFactsAdapter.Request request = ok(facts).request();

    var before = adaptOk(request);
    String fingerprintBefore =
        new ApprovalFingerprintCalculator().fingerprint(before.snapshot());

    // 来源容器事后变化：metadata 增删、Spec 投影/过滤/排序/执行戳版本表改写。
    mutableMetadata.add(new Field("extra", ValueType.STRING, true));
    facts.spec.definition().fields().add("region");
    facts.spec.definition().filters().add(new Filter("region", Operator.EQ, "north"));
    facts.spec.definition().sort().clear();
    facts.spec.stamp().versions().put("route", 9L);

    assertThat(request.metadata()).hasSize(4).containsExactlyElementsOf(METADATA);
    assertThat(request.spec().definition().fields()).containsExactly("id", "name");
    assertThat(request.spec().definition().filters())
        .containsExactly(new Filter("id", Operator.EQ, 101));
    assertThat(request.spec().definition().sort()).containsExactly(new Sort("id", true));
    assertThat(request.spec().stamp().versions())
        .containsExactly(Map.entry("dataset", 1L));
    // 已构造 Request 的适配结果（含指纹）不受来源变化影响。
    var after = adaptOk(request);
    assertThat(new ApprovalFingerprintCalculator().fingerprint(after.snapshot()))
        .isEqualTo(fingerprintBefore);
    assertThat(after.snapshot()).isEqualTo(before.snapshot());
  }

  // ---- preview limit 与页计数不能成为总量上界 ----

  @Test
  void previewLimitNeverBecomesTotalBound() {
    // CallerFacts 无观测页计数槽位；spec.limit（preview limit）任何取值下，
    // 未显式给出 Bounds 时行估计保持 UNKNOWN，不变成 UPPER_BOUND(limit)。
    for (int previewLimit : new int[] {50, 1, 200}) {
      var request = ok(new Facts(detailSpec(previewLimit, false))).request();
      var adapted = adaptOk(request);
      assertThat(adapted.facts().rowsEstimate())
          .as("previewLimit=%s", previewLimit)
          .isEqualTo(SizeEstimate.unknown())
          .isNotInstanceOf(SizeEstimate.Known.class);
      var decision = new ExportApprovalDecider().decide(adapted.facts());
      assertThat(decision.kind()).isEqualTo(ApprovalDecision.Kind.REQUIRED);
      assertThat(decision.reasons()).contains(ApprovalReason.SIZE_UNKNOWN);
    }
    // 上界只能经 sizeBounds 槽位显式给出（服务端确定性事实），且原样消费。
    // Bounds(groupCardinalityUpperBound, fixedTopN)：明细形态消费 fixedTopN。
    var bounded = ok(new Facts(detailSpec(200, false))
        .with(f -> f.bounds = new ExportSizeEstimator.Bounds(null, 5_000L))).request();
    assertThat(bounded.sizeBounds().fixedTopN()).isEqualTo(5_000L);
    var estimate = adaptOk(bounded).facts().rowsEstimate();
    assertThat(estimate).isInstanceOf(SizeEstimate.UpperBound.class);
    assertThat(((SizeEstimate.UpperBound) estimate).value()).isEqualTo(5_000L);
    // 省略上界（null）不是 noBounds 缺省：受控拒绝。
    assertRejected(new Facts(detailSpec(50, false)).with(f -> f.bounds = null),
        Rejection.BOUNDS_MISSING);
  }

  // ---- 规则事实：缺失即拒绝，不伪造缺省/生产默认值 ----

  @Test
  void rulesNeverDefaultedWhenMissing() {
    // rules=null：受控拒绝，装配不构造任何缺省 ApprovalRuleConfig；
    // "没有规则"既不是免审也不是可装配状态。
    assertRejected(new Facts(detailSpec(50, false)).with(f -> f.rules = null),
        Rejection.RULES_MISSING);
    assertThat(Rejection.RULES_MISSING.controlledMessage()).contains("不伪造缺省规则");
    // 已装配 Request 的规则版本只来自调用方快照（此处为测试样本），不经合成。
    assertThat(ok(new Facts(detailSpec(50, false))).request().rules().rulesVersion())
        .isEqualTo("rules-v1");
  }

  @Test
  void blankRulesVersionCannotReachAssemblyAsFabricatedDefault() {
    // 规则版本为空在已验收 ApprovalRuleConfig 模型边界快速失败：
    // 不存在"空版本 + 生产默认阈值"进入装配的路径。
    assertThatThrownBy(() -> new ApprovalRuleConfig(1_000L, 10_000_000L, 100_000L,
        50_000_000L, "", Set.of(ScopeCategory.SELF_SINGLE_GAME)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ApprovalRuleConfig(1_000L, 10_000_000L, 100_000L,
        50_000_000L, "  ", Set.of(ScopeCategory.SELF_SINGLE_GAME)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ---- 负值请求上限快速失败：不静默截断为 0 或缺省 ----

  @Test
  void negativeRequestLimitsFailFastWithoutClamping() {
    assertThatThrownBy(() -> ExportApprovalAdmissionFactSource.assemble(
        new Facts(detailSpec(50, false)).with(f -> f.requestedMaxRows = -1L).build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ExportApprovalAdmissionFactSource.assemble(
        new Facts(detailSpec(50, false)).with(f -> f.requestedMaxBytes = -5L).build()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ---- NESTED-MISSING-01：Spec 嵌套必需结构缺失统一受控拒绝 ----

  @Test
  void nestedDefinitionAndStampMissingAreRejectedNotThrown() {
    // Spec.definition=null / Spec.stamp=null：此前 defensiveSpec 抛
    // NullPointerException；现统一 SPEC_STRUCTURE_MISSING，调用方不会先取得
    // 不完整 Request。
    assertRejected(new Facts(nestedSpec(null, nestedStamp(Map.of("dataset", 1L)))),
        Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("id"), List.of(), List.of(), null), null)),
        Rejection.SPEC_STRUCTURE_MISSING);
  }

  @Test
  void nestedDefinitionRequiredPartsMissingAreRejected() {
    ExecutionStamp stamp = nestedStamp(Map.of("dataset", 1L));
    // context=null：此前静默装配携带 null context 的不完整 Request。
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(null, List.of("id"), List.of(), List.of(), null), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
    // fields/filters/sort 为 null 容器：此前 copyList/copyFilters 抛 NPE。
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, null, List.of(), List.of(), null), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("id"), null, List.of(), null), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("id"), List.of(), null, null), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
    // fields/filters/sort 含 null 条目：此前 requireNonNull 抛 NPE。
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, Arrays.asList("id", null), List.of(), List.of(), null),
        stamp)), Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("id"), Arrays.asList((Filter) null),
            List.of(), null), stamp)), Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("id"), List.of(), Arrays.asList((Sort) null),
            null), stamp)), Rejection.SPEC_STRUCTURE_MISSING);
    // 内部必需值缺失：过滤字段名空白、过滤操作符缺失、排序字段名空白
    // （此前均静默装配成不完整 Request）。
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("id"),
            List.of(new Filter("  ", Operator.EQ, 1)), List.of(), null), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("id"),
            List.of(new Filter("id", null, 1)), List.of(), null), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("id"), List.of(),
            List.of(new Sort(" ", true)), null), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
  }

  @Test
  void nestedStampVersionsMissingAreRejected() {
    PreviewRequest definition =
        nestedDefinition(NESTED_CTX, List.of("id"), List.of(), List.of(), null);
    // versions=null：此前 copyVersions 抛 NullPointerException。
    assertRejected(new Facts(nestedSpec(definition, nestedStamp(null))),
        Rejection.SPEC_STRUCTURE_MISSING);
    // 含 null 键 / null 值：此前 Map.copyOf 抛 NullPointerException。
    Map<String, Long> nullKey = new HashMap<>();
    nullKey.put(null, 1L);
    assertRejected(new Facts(nestedSpec(definition, nestedStamp(nullKey))),
        Rejection.SPEC_STRUCTURE_MISSING);
    Map<String, Long> nullValue = new HashMap<>();
    nullValue.put("dataset", null);
    assertRejected(new Facts(nestedSpec(definition, nestedStamp(nullValue))),
        Rejection.SPEC_STRUCTURE_MISSING);
  }

  @Test
  void nestedAggregationStructureMissingIsRejected() {
    ExecutionStamp stamp = nestedStamp(Map.of("dataset", 1L));
    Aggregation.Metric sumAmount =
        new Aggregation.Metric(Aggregation.Operation.SUM, "amount");
    // groups=null / metrics=null：此前 copyList 抛 NullPointerException。
    assertRejected(new Facts(nestedSpec(nestedDefinition(NESTED_CTX, List.of("region"),
        List.of(), List.of(), new Aggregation(null, List.of(sumAmount))), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(nestedDefinition(NESTED_CTX, List.of("region"),
        List.of(), List.of(), new Aggregation(List.of(), null)), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
    // 含 null 条目 / 空白分组 / 指标缺操作。
    assertRejected(new Facts(nestedSpec(nestedDefinition(NESTED_CTX, List.of("region"),
        List.of(), List.of(), new Aggregation(Arrays.asList("region", null),
            List.of(sumAmount))), stamp)), Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(nestedDefinition(NESTED_CTX, List.of("region"),
        List.of(), List.of(), new Aggregation(List.of(" "), List.of(sumAmount))), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(nestedDefinition(NESTED_CTX, List.of("region"),
        List.of(), List.of(), new Aggregation(List.of(),
            Arrays.asList((Aggregation.Metric) null))), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(nestedDefinition(NESTED_CTX, List.of("region"),
        List.of(), List.of(), new Aggregation(List.of(),
            List.of(new Aggregation.Metric(null, "amount")))), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
  }

  // ---- R3：fields 空白字段名与按 operation 的 metric field 分类 ----

  @Test
  void nestedBlankProjectionFieldNamesAreRejected() {
    ExecutionStamp stamp = nestedStamp(Map.of("dataset", 1L));
    // fields 含 null 以外的空白字段名：D02 只拒绝 null 条目，空白会先
    // 返回 Assembled，再在下游 encodeProjection 的 requireText 抛未分类
    // IllegalArgumentException；现统一 SPEC_STRUCTURE_MISSING。
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("id", "  "), List.of(), List.of(), null),
        stamp)), Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of(""), List.of(), List.of(), null),
        stamp)), Rejection.SPEC_STRUCTURE_MISSING);
    // 既有 null 条目反例保持（R2 已覆盖，此处沿用 null+空白混合复核）。
    assertRejected(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, Arrays.asList(null, " "), List.of(), List.of(), null),
        stamp)), Rejection.SPEC_STRUCTURE_MISSING);
  }

  @Test
  void nestedMetricFieldMissingForFieldRequiringOperationsIsRejected() {
    ExecutionStamp stamp = nestedStamp(Map.of("dataset", 1L));
    // 非 COUNT_ROWS 操作（SUM/AVG/MIN/MAX/COUNT_DISTINCT）的 field 为
    // null/空串/空白：D02 只拒绝 null 条目与缺操作，这些会先 Assembled
    // 再在下游 encodeAggregation 的 requireText/字段查找抛未分类
    // IllegalArgumentException；现统一 SPEC_STRUCTURE_MISSING。
    Aggregation.Operation[] fieldRequiring = {
        Aggregation.Operation.SUM, Aggregation.Operation.AVG,
        Aggregation.Operation.MIN, Aggregation.Operation.MAX,
        Aggregation.Operation.COUNT_DISTINCT};
    for (Aggregation.Operation operation : fieldRequiring) {
      for (String field : new String[] {null, "", "  "}) {
        assertRejected(new Facts(nestedSpec(
            nestedDefinition(NESTED_CTX, List.of("region"), List.of(), List.of(),
                new Aggregation(List.of(),
                    List.of(new Aggregation.Metric(operation, field)))),
            stamp)), Rejection.SPEC_STRUCTURE_MISSING);
      }
    }
    // 既有反例保持：metrics 含 null 条目、operation=null（R2 已覆盖）。
    assertRejected(new Facts(nestedSpec(nestedDefinition(NESTED_CTX, List.of("region"),
        List.of(), List.of(), new Aggregation(List.of(),
            Arrays.asList((Aggregation.Metric) null))), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
    assertRejected(new Facts(nestedSpec(nestedDefinition(NESTED_CTX, List.of("region"),
        List.of(), List.of(), new Aggregation(List.of(),
            List.of(new Aggregation.Metric(null, "amount")))), stamp)),
        Rejection.SPEC_STRUCTURE_MISSING);
  }

  @Test
  void countRowsMetricFieldNullEmptyOrBlankStaysLegal() {
    // COUNT_ROWS 的 field 为 null/空串/空白均属合法既有语义：装配成功，
    // 下游归一为 null；不把这些合法状态误判为结构缺失。
    for (String field : new String[] {null, "", "  "}) {
      var request = ok(new Facts(nestedSpec(
          nestedDefinition(NESTED_CTX, List.of("region"), List.of(), List.of(),
              new Aggregation(List.of("region"),
                  List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, field)))),
          nestedStamp(Map.of("dataset", 1L))))).request();
      assertThat(request.spec().definition().aggregation().metrics())
          .containsExactly(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, field));
      var adapted = adaptOk(request);
      assertThat(adapted.snapshot().query().aggregation().metrics())
          .containsExactly(new ApprovalFactSnapshot.CanonicalMetric("COUNT_ROWS", null));
    }
  }

  @Test
  void countRowsMetricWithNonBlankFieldKeepsDownstreamExceptionContract() {
    // COUNT_ROWS 的非空白 field 属语义非法值而非结构缺失：装配边界放行，
    // 下游既有受控异常契约保留（不被本边界吞掉或改写）。
    var request = ok(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("region"), List.of(), List.of(),
            new Aggregation(List.of(),
                List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, "amount")))),
        nestedStamp(Map.of("dataset", 1L))))).request();
    assertThatThrownBy(() -> adaptOk(request))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void legalEmptyNestedStructuresStillAssemble() {
    // 合法无聚合、空 filters/sort、显式空 versions、空分组聚合仍可装配：
    // 空集合不是缺失，真实缺失也不得被静默当作空集合。
    var noAggregation = ok(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("id"), List.of(), List.of(), null),
        nestedStamp(Map.of())))).request();
    assertThat(noAggregation.spec().definition().aggregation()).isNull();
    assertThat(noAggregation.spec().definition().filters()).isEmpty();
    assertThat(noAggregation.spec().definition().sort()).isEmpty();
    assertThat(noAggregation.spec().stamp().versions()).isEmpty();

    var emptyGroups = ok(new Facts(nestedSpec(
        nestedDefinition(NESTED_CTX, List.of("region"), List.of(), List.of(),
            new Aggregation(List.of(),
                List.of(new Aggregation.Metric(Aggregation.Operation.SUM, "amount")))),
        nestedStamp(Map.of())))).request();
    assertThat(emptyGroups.spec().definition().aggregation().groups()).isEmpty();
    assertThat(emptyGroups.spec().definition().aggregation().metrics()).hasSize(1);
  }

  @Test
  void specStructureMissingMessageIsControlledCategoryOnly() {
    // 受控消息只含类别，不回显子字段名、输入值或敏感哨兵。
    String message = Rejection.SPEC_STRUCTURE_MISSING.controlledMessage();
    assertThat(message).contains("嵌套必需结构缺失").contains("不静默当作空集合或默认值");
    assertThat(message)
        .doesNotContain("definition")
        .doesNotContain("stamp")
        .doesNotContain("context")
        .doesNotContain("versions")
        .doesNotContain("fields")
        .doesNotContain("filters")
        .doesNotContain("groups")
        .doesNotContain("metrics");
    // R3：不回显字段值、操作名或代理项哨兵。
    assertThat(message)
        .doesNotContain("amount")
        .doesNotContain("region")
        .doesNotContain("COUNT_ROWS")
        .doesNotContain("SUM")
        .doesNotContain("\uD800");
  }
}
