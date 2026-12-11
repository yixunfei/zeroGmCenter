package com.gmweb.queryexecution.approval;

import com.gmweb.datasource.TimeBucket;
import com.gmweb.datasource.ConditionGroup;
import com.gmweb.datasource.RelativeTime;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 完整审批事实指纹定向测试（R5 §3.1–3.6 / 任务卡五.1–五.4）。
 * fixture 数值仅测试用，不是生产配置（P-1..P-7 未确认）。
 */
class ExportApprovalFingerprintTest {

  static final ApprovalFingerprintCalculator CALC = new ApprovalFingerprintCalculator();

  // ---- 完整有效基线 fixture（所有成分显式；哨兵值用于卫生断言） ----

  static final String OWNER = "owner-fp-sentinel";
  static final String POLICY_STAMP = "a".repeat(64);
  static final String REQUEST_KEY = "req-key-fp-sentinel";

  static Map<String, CanonicalValue> context() {
    Map<String, CanonicalValue> context = new LinkedHashMap<>();
    context.put("game", new CanonicalValue.OfString("game-77"));
    context.put("environment", new CanonicalValue.OfInt(1201L));
    context.put("region", new CanonicalValue.OfString("cn-east"));
    return context;
  }

  static ApprovalFactSnapshot.CanonicalQuery query() {
    return new ApprovalFactSnapshot.CanonicalQuery(
        context(),
        List.of("player_id", "score"),
        List.of(new ApprovalFactSnapshot.CanonicalFilter(
            "score", "GTE", new CanonicalValue.OfDecimal(new BigDecimal("90.5")), null)),
        List.of(new ApprovalFactSnapshot.CanonicalSort("score", true)),
        null,
        200L,
        41L, 501L, 601L, 701L,
        Map.of("dataset", 9L, "route", 8L));
  }

  static ApprovalFactSnapshot base() {
    return new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1");
  }

  /** 用指定过滤值构造仅含该值过滤的查询（值类型区分/时间/多重集用）。 */
  static ApprovalFactSnapshot.CanonicalQuery queryWithValue(CanonicalValue value) {
    return new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("f"),
        List.of(new ApprovalFactSnapshot.CanonicalFilter("f", "EQ", value, null)),
        List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of());
  }

  static ApprovalFactSnapshot snap(ApprovalFactSnapshot.CanonicalQuery query) {
    return base().withQuery(query);
  }

  static String fp(CanonicalValue value) {
    return CALC.fingerprint(snap(queryWithValue(value)));
  }

  @Test void relativeTimePolicyAndBothFrozenEndpointsChangeFingerprint() {
    var policy = new RelativeTime(RelativeTime.Mode.ROLLING, TimeBucket.Unit.HOUR, 1, "UTC");
    var start = Instant.parse("2026-11-01T12:00:00Z");
    var end = start.plusSeconds(3600);
    var exact = new RelativeTime.Bounds(start, end);
    assertThat(List.of(relativeFingerprint(policy, exact),
        relativeFingerprint(policy, new RelativeTime.Bounds(start.plusMillis(1), end)),
        relativeFingerprint(policy, new RelativeTime.Bounds(start, end.plusMillis(1))),
        relativeFingerprint(new RelativeTime(RelativeTime.Mode.ROLLING, TimeBucket.Unit.MINUTE, 60, "UTC"), exact)))
        .doesNotHaveDuplicates();
  }

  private String relativeFingerprint(RelativeTime policy, RelativeTime.Bounds bounds) {
    var filter = new Filter("created", Operator.IN_RELATIVE_TIME, null, Filter.Requirement.ANY, policy, null);
    var query = new PreviewRequest(new Context(null, null, null, null), List.of("created"), List.of(), List.of(), 10,
        null, new ConditionGroup(ConditionGroup.Logic.OR, List.of(filter), List.of()));
    var stamp = new ExecutionStamp(41, 501, 601, 701, Map.of("dataset", 9L))
        .withQueryDefinitionVersion(DatasetQueryPlanner.RELATIVE_TIME_VERSION);
    var spec = new Spec(41, query, stamp, List.of(bounds));
    return CALC.fingerprint(snap(ApprovalQuerySnapshotFactory.create(spec, List.of(new Field("created", ValueType.DATETIME, false)))));
  }

  @Test void theSameElementScopeIsBoundToTheReviewedFingerprint() {
    var existing = query();
    var leaf = existing.filters().get(0);
    var fingerprints = List.of("scope-a", "scope-b").stream().map(field -> {
      var group = new ApprovalFactSnapshot.CanonicalFilterGroup(ConditionGroup.Logic.NESTED_AND, List.of(leaf), List.of(), field);
      var scoped = new ApprovalFactSnapshot.CanonicalQuery(existing.context(), existing.fields(), List.of(), existing.sort(),
          existing.aggregation(), existing.limit(), existing.datasetId(), existing.routeId(), existing.bindingId(),
          existing.connectionId(), existing.versions(), group);
      return CALC.fingerprint(snap(scoped));
    }).toList();
    assertThat(fingerprints).doesNotHaveDuplicates();
  }

  // ---- 五.1 F-1..F-11 逐成分变更断言哈希变化 ----

  @Test
  void everyFactComponentChangesFingerprint() {
    String base = CALC.fingerprint(base());
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        102L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1")))
        .isNotEqualTo(base); // F-1 tenant
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, "other-owner", null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1")))
        .isNotEqualTo(base); // F-2 owner
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, 909L, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1")))
        .isNotEqualTo(base); // F-2 scheduleId 出现
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, null, 12L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1")))
        .isNotEqualTo(base); // F-3 questionId
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 4L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1")))
        .isNotEqualTo(base); // F-3 questionVersion
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 42L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1")))
        .isNotEqualTo(base); // F-4 datasetId
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.JSON, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1")))
        .isNotEqualTo(base); // F-7 format
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1001L, 20480L), REQUEST_KEY, "rules-fp-v1")))
        .isNotEqualTo(base); // F-8 rows
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20481L), REQUEST_KEY, "rules-fp-v1")))
        .isNotEqualTo(base); // F-8 bytes
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), "other-request-key", "rules-fp-v1")))
        .isNotEqualTo(base); // F-10 requestKey
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v2")))
        .isNotEqualTo(base); // F-11 rulesVersion
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), "b".repeat(64),
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1")))
        .isNotEqualTo(base); // F-6 policyStamp
  }

  @Test
  void f5QueryComponentsEachChangeFingerprint() {
    String base = CALC.fingerprint(base());
    // F-5 查询值（过滤比较值 90.5 → 91.5）
    var changedValue = new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("player_id", "score"),
        List.of(new ApprovalFactSnapshot.CanonicalFilter(
            "score", "GTE", new CanonicalValue.OfDecimal(new BigDecimal("91.5")), null)),
        List.of(new ApprovalFactSnapshot.CanonicalSort("score", true)), null,
        200L, 41L, 501L, 601L, 701L, Map.of("dataset", 9L, "route", 8L));
    assertThat(CALC.fingerprint(snap(changedValue))).isNotEqualTo(base);
    // F-5 具体范围（context 的 game 值变化；不用 SELF/CROSS 枚举替代具体范围）
    Map<String, CanonicalValue> otherContext = new LinkedHashMap<>(context());
    otherContext.put("game", new CanonicalValue.OfString("game-78"));
    var changedScope = new ApprovalFactSnapshot.CanonicalQuery(
        otherContext, List.of("player_id", "score"), query().filters(), query().sort(), null,
        200L, 41L, 501L, 601L, 701L, Map.of("dataset", 9L, "route", 8L));
    assertThat(CALC.fingerprint(snap(changedScope))).isNotEqualTo(base);
    // F-5 范围槽位增减（environment 消失 = Context 可选槽位为 null 的建模边界）
    Map<String, CanonicalValue> lessContext = new LinkedHashMap<>(context());
    lessContext.remove("environment");
    var removedScope = new ApprovalFactSnapshot.CanonicalQuery(
        lessContext, List.of("player_id", "score"), query().filters(), query().sort(), null,
        200L, 41L, 501L, 601L, 701L, Map.of("dataset", 9L, "route", 8L));
    assertThat(CALC.fingerprint(snap(removedScope))).isNotEqualTo(base);
    // F-5 投影次序换位（保序语义）
    var swappedProjection = new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("score", "player_id"), query().filters(), query().sort(), null,
        200L, 41L, 501L, 601L, 701L, Map.of("dataset", 9L, "route", 8L));
    assertThat(CALC.fingerprint(snap(swappedProjection))).isNotEqualTo(base);
    // F-5 排序次序换位（两条排序换位）
    var twoSorts = List.of(
        new ApprovalFactSnapshot.CanonicalSort("score", true),
        new ApprovalFactSnapshot.CanonicalSort("player_id", false));
    var swappedSorts = List.of(
        new ApprovalFactSnapshot.CanonicalSort("player_id", false),
        new ApprovalFactSnapshot.CanonicalSort("score", true));
    String two = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("player_id"), List.of(), twoSorts, null, 200L, 41L, 501L, 601L, 701L, Map.of())));
    String swapped = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("player_id"), List.of(), swappedSorts, null, 200L, 41L, 501L, 601L, 701L, Map.of())));
    assertThat(two).isNotEqualTo(swapped);
    // F-5 聚合出现
    var withAggregation = new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("player_id"), List.of(), List.of(),
        new ApprovalFactSnapshot.CanonicalAggregation(
            List.of("region"), List.of(new ApprovalFactSnapshot.CanonicalMetric("SUM", "score"))),
        200L, 41L, 501L, 601L, 701L, Map.of("dataset", 9L, "route", 8L));
    assertThat(CALC.fingerprint(snap(withAggregation))).isNotEqualTo(base);
    // F-5 执行戳各身份与 versions 项逐个变化
    for (int i = 0; i < 6; i++) {
      long datasetId = i == 0 ? 42L : 41L;
      long routeId = i == 1 ? 502L : 501L;
      long bindingId = i == 2 ? 602L : 601L;
      long connectionId = i == 3 ? 702L : 701L;
      Map<String, Long> versions =
          i == 4 ? Map.of("dataset", 10L, "route", 8L)
              : i == 5 ? Map.of("dataset", 9L, "route", 9L) : Map.of("dataset", 9L, "route", 8L);
      var stampChanged = new ApprovalFactSnapshot.CanonicalQuery(
          context(), List.of("player_id", "score"), query().filters(), query().sort(), null,
          200L, datasetId, routeId, bindingId, connectionId, versions);
      assertThat(CALC.fingerprint(snap(stampChanged)))
          .as("F-5 执行戳成分 %s 变化", i)
          .isNotEqualTo(base);
    }
    // F-5 limit 变化
    var changedLimit = new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("player_id", "score"), query().filters(), query().sort(), null,
        201L, 41L, 501L, 601L, 701L, Map.of("dataset", 9L, "route", 8L));
    assertThat(CALC.fingerprint(snap(changedLimit))).isNotEqualTo(base);
  }

  @Test
  void timeBucketFieldUnitAndTimeZoneAreBoundToApproval() {
    var day = new TimeBucket(TimeBucket.Unit.DAY, null);
    var month = new TimeBucket(TimeBucket.Unit.MONTH, null);
    var localDay = new TimeBucket(TimeBucket.Unit.DAY, "Asia/Shanghai");
    java.util.function.Function<Map<String, TimeBucket>, String> fingerprint = buckets -> {
      var aggregation = new ApprovalFactSnapshot.CanonicalAggregation(List.of("created", "updated"),
          List.of(new ApprovalFactSnapshot.CanonicalMetric("COUNT_ROWS", null)), buckets);
      return CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(context(), List.of("created", "updated"),
          List.of(), List.of(), aggregation, 20L, 41L, 501L, 601L, 701L, Map.of())));
    };
    assertThat(List.of(fingerprint.apply(Map.of()), fingerprint.apply(Map.of("created", day)),
        fingerprint.apply(Map.of("updated", day)), fingerprint.apply(Map.of("created", month)),
        fingerprint.apply(Map.of("created", localDay)))).doesNotHaveDuplicates();
    Map<String, TimeBucket> ordered = new LinkedHashMap<>();
    ordered.put("created", day);
    ordered.put("updated", month);
    Map<String, TimeBucket> reordered = new LinkedHashMap<>();
    reordered.put("updated", month);
    reordered.put("created", day);
    assertThat(fingerprint.apply(ordered)).isEqualTo(fingerprint.apply(reordered));
  }

  @Test
  void groupOperatorAndPlacementAreBoundToApproval() {
    var filter = query().filters().get(0);
    var all = new ApprovalFactSnapshot.CanonicalFilterGroup(ConditionGroup.Logic.AND, List.of(filter), List.of());
    var any = new ApprovalFactSnapshot.CanonicalFilterGroup(ConditionGroup.Logic.OR, List.of(filter), List.of());
    var nested = new ApprovalFactSnapshot.CanonicalFilterGroup(ConditionGroup.Logic.AND, List.of(), List.of(any));
    var baseline = query();
    List<String> values = new ArrayList<>();
    values.add(CALC.fingerprint(snap(baseline)));
    for (var group : List.of(all, any, nested)) {
      values.add(CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
          baseline.context(), baseline.fields(), baseline.filters(), baseline.sort(), baseline.aggregation(), baseline.limit(),
          baseline.datasetId(), baseline.routeId(), baseline.bindingId(), baseline.connectionId(), baseline.versions(), group))));
    }
    assertThat(values).doesNotHaveDuplicates();
  }

  @Test
  void manualVersusScheduledAndDistinctScheduleIdsDiffer() {
    // 同 owner 同 requestKey：手动（scheduleId=null） vs 计划（909）→ 不同身份
    String manual = CALC.fingerprint(base());
    String scheduled = CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, 909L, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1"));
    assertThat(manual).isNotEqualTo(scheduled);
    // 两个不同 scheduleId → 不同
    String otherSchedule = CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, 910L, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1"));
    assertThat(scheduled).isNotEqualTo(otherSchedule);
  }

  @Test
  void f9FormatExecutableFactIsBoundAndDerived() {
    // F-9 由格式能力导出（真源 ExportFormat.executable()，不可外部布尔覆盖）：
    // CSV 与 JSON 的差异同时携带 F-7 名与 F-9 能力两个字段，能力反转不可伪造
    String csv = CALC.fingerprint(base());
    String json = CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.JSON, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1"));
    assertThat(csv).isNotEqualTo(json);
    // 能力标签确实入编码（CSV=true/JSON=true 是枚举真源，非外部输入；JSON-WRITER R1 后
    // 两种格式都可执行，能力翻转仍不可由外部布尔伪造）
    assertThat(ExportFormat.CSV.executable()).isTrue();
    assertThat(ExportFormat.JSON.executable()).isTrue();
    // 纯编码可表示 JSON/不可执行组合，但受理 REJECT 仍由 POLICY 负责——
    // 本测试只证明事实组合可编码，不创建或执行任何 JSON 任务
    assertThat(json).matches("[0-9a-f]{64}");
  }

  // ---- 五.2 等价输入稳定 ----

  @Test
  void equivalentInputsProduceStableFingerprint() {
    // map 插入顺序变化（context 与 versions 换插入序）
    Map<String, CanonicalValue> contextA = new LinkedHashMap<>();
    contextA.put("game", new CanonicalValue.OfString("game-77"));
    contextA.put("environment", new CanonicalValue.OfInt(1201L));
    contextA.put("region", new CanonicalValue.OfString("cn-east"));
    Map<String, CanonicalValue> contextB = new LinkedHashMap<>();
    contextB.put("region", new CanonicalValue.OfString("cn-east"));
    contextB.put("environment", new CanonicalValue.OfInt(1201L));
    contextB.put("game", new CanonicalValue.OfString("game-77"));
    ApprovalFactSnapshot a = snap(new ApprovalFactSnapshot.CanonicalQuery(
        contextA, List.of("f"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of("k1", 1L, "k2", 2L)));
    ApprovalFactSnapshot b = snap(new ApprovalFactSnapshot.CanonicalQuery(
        contextB, List.of("f"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of("k2", 2L, "k1", 1L)));
    assertThat(CALC.fingerprint(a)).isEqualTo(CALC.fingerprint(b));
    // 重复计算稳定
    assertThat(CALC.fingerprint(a)).isEqualTo(CALC.fingerprint(a));
    // 等价时刻（同毫秒内纳秒微调）稳定
    CanonicalValue.OfInstant t1 = new CanonicalValue.OfInstant(Instant.ofEpochMilli(5000).plusNanos(1));
    CanonicalValue.OfInstant t2 = new CanonicalValue.OfInstant(Instant.ofEpochMilli(5000).plusNanos(2));
    assertThat(fp(t1)).isEqualTo(fp(t2));
    // 显式无序多重集重排等价
    CanonicalValue.OfMultiset setA = new CanonicalValue.OfMultiset(List.of(
        new CanonicalValue.OfString("b"), new CanonicalValue.OfString("a")));
    CanonicalValue.OfMultiset setB = new CanonicalValue.OfMultiset(List.of(
        new CanonicalValue.OfString("a"), new CanonicalValue.OfString("b")));
    assertThat(fp(setA)).isEqualTo(fp(setB));
  }

  @Test
  void orderChangesAndMultisetCardinalityChangeFingerprint() {
    // 有序列表换位不同（过滤列表保序）
    var filterA = new ApprovalFactSnapshot.CanonicalFilter("a", "EQ", new CanonicalValue.OfInt(1L), null);
    var filterB = new ApprovalFactSnapshot.CanonicalFilter("b", "EQ", new CanonicalValue.OfInt(2L), null);
    String order1 = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("f"), List.of(filterA, filterB), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    String order2 = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("f"), List.of(filterB, filterA), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    assertThat(order1).isNotEqualTo(order2);
    // 多重集增减重复必不同（1×a vs 2×a）
    CanonicalValue.OfMultiset once = new CanonicalValue.OfMultiset(List.of(new CanonicalValue.OfString("a")));
    CanonicalValue.OfMultiset twice = new CanonicalValue.OfMultiset(List.of(
        new CanonicalValue.OfString("a"), new CanonicalValue.OfString("a")));
    assertThat(fp(once)).isNotEqualTo(fp(twice));
  }

  @Test
  void nullEmptyStringAndEmptyContainersAreDistinct() {
    // null 值过滤（判空操作符） vs 空串值 vs 无过滤——三种事实三种指纹
    String nullValue = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("f"),
        List.of(new ApprovalFactSnapshot.CanonicalFilter("f", "IS_NULL", null, null)),
        List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    String emptyString = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("f"),
        List.of(new ApprovalFactSnapshot.CanonicalFilter("f", "EQ", new CanonicalValue.OfString(""), null)),
        List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    String noFilter = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("f"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    assertThat(nullValue).isNotEqualTo(emptyString);
    assertThat(nullValue).isNotEqualTo(noFilter);
    assertThat(emptyString).isNotEqualTo(noFilter);
    // 无聚合（null）与空分组聚合（合法空分组 + 至少一指标）不同
    var emptyGroups = new ApprovalFactSnapshot.CanonicalAggregation(
        List.of(), List.of(new ApprovalFactSnapshot.CanonicalMetric("COUNT_ROWS", null)));
    String noAggregation = CALC.fingerprint(base());
    String emptyGroupAggregation = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("f"), List.of(), List.of(), emptyGroups, 10L, 1L, 2L, 3L, 4L, Map.of())));
    assertThat(noAggregation).isNotEqualTo(emptyGroupAggregation);
    // versions 完整版本结构为必需事实（V01 REQUIRED-VERSIONS 反例移植）：
    // null（缺失整个版本 map）构造即拒，不推迟到接线层；显式空 map 合法表示
    // 空版本集合，与任一实际版本项不同
    assertThatThrownBy(() -> new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("f"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("versions");
    String emptyVersions = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("f"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    String withVersion = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("f"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of("dataset", 1L))));
    assertThat(emptyVersions).isNotEqualTo(withVersion);
  }

  @Test
  void frozenBudgetNotAffectedByOriginalRequestOrLimitsChanges() {
    // F-8 只绑定冻结预算：本模块输入不含原始请求/当前 limits，指纹只随冻结值变化
    String once = CALC.fingerprint(base());
    assertThat(CALC.fingerprint(base())).isEqualTo(once); // 稳定
    assertThat(CALC.fingerprint(new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(2000L, 20480L), REQUEST_KEY, "rules-fp-v1")))
        .isNotEqualTo(once); // 冻结值变化即指纹变化
  }

  // ---- 五.3 分隔符碰撞 / UTF-8 / 类型区分 / 独立 oracle ----

  @Test
  void separatorCollisionProduceDifferentFingerprints() {
    // 无长度前缀拼接会碰撞的值对：("ab","c") vs ("a","bc")；长度前缀区分
    byte[] bytesA = new ApprovalCanonicalEncoder().encode(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("ab", "c"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    byte[] bytesB = new ApprovalCanonicalEncoder().encode(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("a", "bc"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    assertThat(bytesA).isNotEqualTo(bytesB);
    assertThat(CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("ab", "c"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of()))))
        .isNotEqualTo(CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
            context(), List.of("a", "bc"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of()))));
    // 含分隔符字面量的字符串值不与结构边界混淆（长度前缀整体跳过内容）
    String tricky = "a:bc\u0001\u0002{}[],\"\\";
    String trickyTail = "bc\u0001\u0002{}[],\"\\";
    assertThat(tricky).isNotNull();
    String normal = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of(tricky), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    String other = CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("a", trickyTail),
        List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    assertThat(normal).isNotEqualTo(other);
  }

  @Test
  void utf8ByteLengthsAndSupplementaryCharactersAreExact() {
    // 中文（BMP）3 字节/字符；补充平面（代理对）4 字节——UTF-8 字节长度精确
    String chinese = "中文标识";
    byte[] chineseBytes = chinese.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertThat(chineseBytes).hasSize(12);
    byte[] bytes = new ApprovalCanonicalEncoder().encode(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of(chinese), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    assertThat(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)).contains(chinese);
    String supplementary = "𝕏𝕐"; // U+1D54F U+1D550，各 4 字节
    assertThat(supplementary.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(8);
    CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of(supplementary), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
    // 孤立高/低代理项：顶层与嵌套（投影、过滤值、context 值、owner）都拒绝
    String loneHigh = "bad-\uD800";
    String loneLow = "bad-\uDC00";
    for (String lone : List.of(loneHigh, loneLow)) {
      assertThatThrownBy(() -> CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
          context(), List.of(lone), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of()))))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
          context(), List.of("ok"), List.of(new ApprovalFactSnapshot.CanonicalFilter(
              "f", "EQ", new CanonicalValue.OfString(lone), null)),
          List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of()))))
          .isInstanceOf(IllegalArgumentException.class);
      Map<String, CanonicalValue> badContext = Map.of("k", new CanonicalValue.OfString(lone));
      assertThatThrownBy(() -> CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
          badContext, List.of("f"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of()))))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() -> CALC.fingerprint(new ApprovalFactSnapshot(
        101L, "o\uD800", null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void integerDecimalStringAndLongBoundsAreTypeDistinct() {
    // 整数 1 / 小数 1 / 字符串 "1" 三种不同类型编码 → 不同指纹
    String intFp = fp(new CanonicalValue.OfInt(1L));
    String decimalFp = fp(new CanonicalValue.OfDecimal(new BigDecimal("1")));
    String stringFp = fp(new CanonicalValue.OfString("1"));
    assertThat(decimalFp).isNotEqualTo(intFp);
    assertThat(stringFp).isNotEqualTo(intFp);
    assertThat(decimalFp).isNotEqualTo(stringFp);
    // 布尔 1 与整数 1 也不同（类型标签先于内容）
    assertThat(fp(new CanonicalValue.OfBool(true))).isNotEqualTo(intFp);
    // 小数按数值规范化（R5 §3.6，V01 CANONICAL-CONTRACT 反例移植）：数值等价的
    // 1.0/1.00/1 同一规范值同指纹；所有零（-0.0/0.0/0.00）同编码；小数保留
    // 'd' 类型标签，与整数 1（'i'）、字符串 "1"（'s'）仍不同
    assertThat(fp(new CanonicalValue.OfDecimal(new BigDecimal("1.0"))))
        .isEqualTo(fp(new CanonicalValue.OfDecimal(new BigDecimal("1.00"))));
    assertThat(fp(new CanonicalValue.OfDecimal(new BigDecimal("1"))))
        .isEqualTo(fp(new CanonicalValue.OfDecimal(new BigDecimal("1.0"))));
    assertThat(fp(new CanonicalValue.OfDecimal(new BigDecimal("-0.0"))))
        .isEqualTo(fp(new CanonicalValue.OfDecimal(new BigDecimal("0.0"))));
    assertThat(fp(new CanonicalValue.OfDecimal(new BigDecimal("0.00"))))
        .isEqualTo(fp(new CanonicalValue.OfDecimal(new BigDecimal("0"))));
    assertThat(decimalFp).isNotEqualTo(intFp);
    assertThat(decimalFp).isNotEqualTo(stringFp);
    assertThat(fp(new CanonicalValue.OfInt(Long.MIN_VALUE)))
        .isNotEqualTo(fp(new CanonicalValue.OfInt(Long.MAX_VALUE)));
    byte[] bytes = new ApprovalCanonicalEncoder().encode(snap(
        queryWithValue(new CanonicalValue.OfInt(Long.MIN_VALUE))));
    assertThat(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
        .contains("-9223372036854775808");
  }

  @Test
  void independentOracleComputesExpectedSha256() throws Exception {
    // 独立 oracle：不调用被测编码器，按 javadoc 协议手工推导最小快照的
    // 规范字节与 SHA-256。协议：前缀 s:len:bytes；record m:count: fields；
    // field f:nameLen:name value；int i:len:digits；bool b:len:true/false；
    // null n（R5 显式特例，无长度）；list l:size:...；map m:size:(key value)...
    byte[] prefixBytes = "gmweb.export.approval.v1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    java.io.ByteArrayOutputStream oracle = new java.io.ByteArrayOutputStream();
    oracle.write('s');
    oracle.write(Integer.toString(prefixBytes.length).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    oracle.write(':');
    oracle.write(prefixBytes);
    oracle.write('m');
    oracle.write(Integer.toString(14).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    oracle.write(':');
    writeOracleField(oracle, "F1.tenantId");
    writeOracleInt(oracle, 101L);
    writeOracleField(oracle, "F2.owner");
    writeOracleString(oracle, "o");
    writeOracleField(oracle, "F2.scheduleId");
    writeOracleNull(oracle);
    writeOracleField(oracle, "F3.questionId");
    writeOracleInt(oracle, 11L);
    writeOracleField(oracle, "F3.questionVersion");
    writeOracleInt(oracle, 3L);
    writeOracleField(oracle, "F4.datasetId");
    writeOracleInt(oracle, 41L);
    writeOracleField(oracle, "F5.query");
    oracle.write('m');
    oracle.write(Integer.toString(11).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    oracle.write(':');
    writeOracleField(oracle, "context");
    oracle.write('m');
    oracle.write("0:".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    writeOracleField(oracle, "F5.fields");
    oracle.write('l');
    oracle.write("1:".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    writeOracleString(oracle, "f");
    writeOracleField(oracle, "F5.filters");
    oracle.write('l');
    oracle.write("0:".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    writeOracleField(oracle, "F5.sort");
    oracle.write('l');
    oracle.write("0:".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    writeOracleField(oracle, "F5.aggregation");
    writeOracleNull(oracle);
    writeOracleField(oracle, "F5.limit");
    writeOracleInt(oracle, 10L);
    writeOracleField(oracle, "F5.stamp.datasetId");
    writeOracleInt(oracle, 1L);
    writeOracleField(oracle, "F5.stamp.routeId");
    writeOracleInt(oracle, 2L);
    writeOracleField(oracle, "F5.stamp.bindingId");
    writeOracleInt(oracle, 3L);
    writeOracleField(oracle, "F5.stamp.connectionId");
    writeOracleInt(oracle, 4L);
    writeOracleField(oracle, "F5.stamp.versions");
    oracle.write('m');
    oracle.write("0:".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    writeOracleField(oracle, "F6.policyStamp");
    writeOracleString(oracle, "p");
    writeOracleField(oracle, "F7.format");
    writeOracleString(oracle, "CSV");
    writeOracleField(oracle, "F8.budgetRows");
    writeOracleInt(oracle, 1000L);
    writeOracleField(oracle, "F8.budgetBytes");
    writeOracleInt(oracle, 2048L);
    writeOracleField(oracle, "F9.formatExecutable");
    writeOracleBool(oracle, true);
    writeOracleField(oracle, "F10.requestKey");
    writeOracleString(oracle, "r");
    writeOracleField(oracle, "F11.rulesVersion");
    writeOracleString(oracle, "v");
    byte[] oracleBytes = oracle.toByteArray();
    String oracleHash = java.util.HexFormat.of().formatHex(
        java.security.MessageDigest.getInstance("SHA-256").digest(oracleBytes));
    ApprovalFactSnapshot snapshot = new ApprovalFactSnapshot(
        101L, "o", null, 11L, 3L, 41L,
        new ApprovalFactSnapshot.CanonicalQuery(
            Map.of(), List.of("f"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of()),
        "p", ExportFormat.CSV, new ApprovalBudget(1000L, 2048L), "r", "v");
    byte[] encoded = new ApprovalCanonicalEncoder().encode(snapshot);
    assertThat(encoded).isEqualTo(oracleBytes);
    assertThat(CALC.fingerprint(snapshot)).isEqualTo(oracleHash);
  }

  private static void writeOracleField(java.io.ByteArrayOutputStream out, String name) throws java.io.IOException {
    byte[] bytes = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    out.write('f');
    out.write(Integer.toString(bytes.length).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    out.write(':');
    out.write(bytes);
  }

  private static void writeOracleString(java.io.ByteArrayOutputStream out, String value) throws java.io.IOException {
    byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    out.write('s');
    out.write(Integer.toString(bytes.length).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    out.write(':');
    out.write(bytes);
  }

  private static void writeOracleInt(java.io.ByteArrayOutputStream out, long value) throws java.io.IOException {
    byte[] digits = Long.toString(value).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    out.write('i');
    out.write(Integer.toString(digits.length).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    out.write(':');
    out.write(digits);
  }

  private static void writeOracleBool(java.io.ByteArrayOutputStream out, boolean value) throws java.io.IOException {
    byte[] text = Boolean.toString(value).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    out.write('b');
    out.write(Integer.toString(text.length).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    out.write(':');
    out.write(text);
  }

  private static void writeOracleNull(java.io.ByteArrayOutputStream out) throws java.io.IOException {
    out.write('n'); // R5 显式特例：null 无长度无载荷
  }

  // ---- 五.4 所有权/别名/域外/异常卫生 ----

  @Test
  void sourceMutationDoesNotChangeSnapshotOrFingerprint() {
    // 来源容器事后变化不影响已构造快照（深层所有权：防御复制）
    Map<String, CanonicalValue> context = new LinkedHashMap<>();
    context.put("game", new CanonicalValue.OfString("game-77"));
    List<String> fields = new java.util.ArrayList<>(List.of("player_id"));
    List<ApprovalFactSnapshot.CanonicalFilter> filters = new java.util.ArrayList<>();
    List<ApprovalFactSnapshot.CanonicalSort> sorts = new java.util.ArrayList<>();
    Map<String, Long> versions = new LinkedHashMap<>();
    versions.put("dataset", 9L);
    ApprovalFactSnapshot.CanonicalQuery query = new ApprovalFactSnapshot.CanonicalQuery(
        context, fields, filters, sorts, null, 10L, 1L, 2L, 3L, 4L, versions);
    ApprovalFactSnapshot snapshot = snap(query);
    String before = CALC.fingerprint(snapshot);
    context.put("environment", new CanonicalValue.OfInt(1L));
    fields.add("score");
    filters.add(new ApprovalFactSnapshot.CanonicalFilter("f", "EQ", new CanonicalValue.OfInt(1L), null));
    sorts.add(new ApprovalFactSnapshot.CanonicalSort("f", true));
    versions.put("dataset", 99L);
    assertThat(CALC.fingerprint(snapshot)).isEqualTo(before);
  }

  @Test
  void mutableDecimalSubclassIsRejectedAndExactTypesOnly() {
    // 值域封闭：非 BigDecimal 精确类型的子类进入即拒（H07 AEF 同源纪律）
    class MutableDecimal extends BigDecimal {
      MutableDecimal(String value) { super(value); }
    }
    assertThatThrownBy(() -> new CanonicalValue.OfDecimal(new MutableDecimal("1.5")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("BigDecimal");
    // 未知 Number（如 Integer/Double）不是 CanonicalValue，sealed 类型系统
    // 在编译期封闭；运行期可表达的是 OfInt/OfDecimal 的精确性，上面已证。
    assertThat(new CanonicalValue.OfDecimal(new BigDecimal("1.5")).value())
        .isEqualByComparingTo("1.5");
    // 构造即规范化：数值等价输入的 value() 已是规范十进制（无意义标度消除）
    assertThat(new CanonicalValue.OfDecimal(new BigDecimal("1.0")).value()).hasScaleOf(0);
    assertThat(new CanonicalValue.OfDecimal(new BigDecimal("0.00")).value()).hasScaleOf(0);
  }

  @Test
  void requiredFactMissingIsRejectedWithCategoryMessage() {
    // 必需事实缺失：构造即拒；消息只有类别名，不含原始值
    assertThatThrownBy(() -> new ApprovalFactSnapshot(
        101L, null, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1"))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("owner");
    assertThatThrownBy(() -> new ApprovalFactSnapshot(
        101L, " ", null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("owner");
    assertThatThrownBy(() -> new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, null, POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1"))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("F-5");
    assertThatThrownBy(() -> new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), "  ",
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("policyStamp");
    assertThatThrownBy(() -> new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        null, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1"))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("F-7");
    assertThatThrownBy(() -> new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, null, REQUEST_KEY, "rules-fp-v1"))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("F-8");
    assertThatThrownBy(() -> new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), "", "rules-fp-v1"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("requestKey");
    assertThatThrownBy(() -> new ApprovalFactSnapshot(
        101L, OWNER, null, 11L, 3L, 41L, query(), POLICY_STAMP,
        ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, " "))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("rulesVersion");
  }

  @Test
  void blankNotAllowedInsideQueryStructure() {
    // 查询结构内必需名称不可空/空白；候选列表不可为空列表；value/candidates 不可同时提供
    assertThatThrownBy(() -> new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of(" "), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ApprovalFactSnapshot.CanonicalFilter(
        "f", "IN", null, List.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ApprovalFactSnapshot.CanonicalFilter(
        "f", "EQ", new CanonicalValue.OfInt(1L), List.of(new CanonicalValue.OfInt(1L))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ApprovalFactSnapshot.CanonicalAggregation(
        List.of(), List.of()))
        .isInstanceOf(IllegalArgumentException.class);
    // 空多重集是合法空容器（与 null/非空多重集区分），构造不拒绝
    assertThat(new CanonicalValue.OfMultiset(List.of()).elements()).isEmpty();
  }

  @Test
  void exceptionsDoNotLeakSentinelValues() {
    // 异常卫生：拒绝消息不包含哨兵敏感值（owner/requestKey/policyStamp/过滤值原文）
    RuntimeException thrown = new IllegalStateException("初始化哨兵");
    try {
      new ApprovalFactSnapshot(101L, " ", null, 11L, 3L, 41L, query(), POLICY_STAMP,
          ExportFormat.CSV, new ApprovalBudget(1000L, 20480L), REQUEST_KEY, "rules-fp-v1");
    } catch (RuntimeException e) {
      thrown = e;
    }
    assertThat(thrown.getMessage())
        .doesNotContain(OWNER).doesNotContain(REQUEST_KEY).doesNotContain(POLICY_STAMP);
    try {
      CALC.fingerprint(snap(new ApprovalFactSnapshot.CanonicalQuery(
          context(), List.of("bad-\uD800"), List.of(), List.of(), null, 10L, 1L, 2L, 3L, 4L, Map.of())));
      throw new IllegalStateException("不应到达：孤立代理项必须被拒绝");
    } catch (IllegalArgumentException expected) {
      assertThat(expected.getMessage())
          .doesNotContain("bad-")
          .contains("代理项");
    }
  }

  @Test
  void defaultStringRepresentationsDoNotLeakSentinelValues() {
    // V01 SAFE-STRING 反例移植：String.valueOf 即达公共默认表示，无需日志框架；
    // 顶层与全部嵌套 record/值/容器的 toString 只输出受控类别标记，不打印
    // 任何事实值、原始规范字节或完整快照
    var filter = new ApprovalFactSnapshot.CanonicalFilter("score", "EQ",
        new CanonicalValue.OfString("filter-str-sentinel"), null);
    var sort = new ApprovalFactSnapshot.CanonicalSort("score", true);
    var aggregation = new ApprovalFactSnapshot.CanonicalAggregation(
        List.of("region"), List.of(new ApprovalFactSnapshot.CanonicalMetric("SUM", "score")));
    var query = new ApprovalFactSnapshot.CanonicalQuery(
        context(), List.of("player_id", "score"), List.of(filter), List.of(sort), aggregation,
        200L, 41L, 501L, 601L, 701L, Map.of("dataset", 9L));
    ApprovalFactSnapshot snapshot = snap(query);
    var multiset = new CanonicalValue.OfMultiset(List.of(new CanonicalValue.OfString("ms-sentinel")));
    for (Object exposed : new Object[] {
        snapshot, query, filter, sort, aggregation, aggregation.metrics().get(0),
        new CanonicalValue.OfString("str-sentinel"), new CanonicalValue.OfInt(1L),
        new CanonicalValue.OfDecimal(new BigDecimal("1.5")), new CanonicalValue.OfBool(true),
        new CanonicalValue.OfInstant(Instant.ofEpochMilli(5000)), new CanonicalValue.OfNull(),
        multiset, multiset.elements()}) {
      assertThat(String.valueOf(exposed))
          .doesNotContain("sentinel")
          .doesNotContain(OWNER)
          .doesNotContain(REQUEST_KEY)
          .doesNotContain(POLICY_STAMP);
    }
  }
}
