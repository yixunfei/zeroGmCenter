package com.gmweb.queryexecution.approval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * 查询事实纯适配器定向测试（H20-EXPORT-APPROVAL-QUERY-SNAPSHOT / R1）。
 *
 * <p>期望值全部独立手工构造（不经适配器生成），逐项比对后再送真实
 * {@link ApprovalFingerprintCalculator}；覆盖真实 Spec/PreviewRequest/
 * ExecutionStamp/Filter/Aggregation 样本、四个 Context 槽位、字段类型规范化、
 * 判空忽略值、IN 保序、深层所有权、UTF-8 纪律与异常卫生。
 */
class ApprovalQuerySnapshotFactoryTest {

  // ---- 固定样本构件 ----

  private static List<Field> metadata() {
    return List.of(
        new Field("id", ValueType.INTEGER, true),
        new Field("name", ValueType.STRING, true),
        new Field("amount", ValueType.DECIMAL, true),
        new Field("active", ValueType.BOOLEAN, true),
        new Field("created_date", ValueType.DATE, true),
        new Field("updated_at", ValueType.DATETIME, true),
        new Field("region", ValueType.STRING, true),
        new Field("tags", ValueType.OBJECT, true),
        new Field("payload", ValueType.ARRAY, true),
        new Field("mystery", ValueType.UNKNOWN, true));
  }

  private static Context sampleContext() {
    return new Context(7L, "cn-north", null, 3L);
  }

  /** 完整真实样本（含有序投影/过滤/排序/聚合、全部 Context 槽位、执行戳与版本）。 */
  private static Spec sampleSpec() {
    List<String> fields = new ArrayList<>(List.of("id", "name"));
    List<Filter> filters = new ArrayList<>();
    filters.add(new Filter("id", Operator.EQ, 101));
    filters.add(new Filter("name", Operator.IN, new ArrayList<>(List.of("a", "b", "a"))));
    filters.add(new Filter("amount", Operator.IS_NULL, new Object()));
    filters.add(new Filter("created_date", Operator.GT, "2026-01-01"));
    filters.add(new Filter("active", Operator.EQ, Boolean.TRUE));
    filters.add(new Filter("updated_at", Operator.LTE, "2026-01-01T00:00:00Z"));
    List<Sort> sort = new ArrayList<>(List.of(new Sort("id", true), new Sort("name", false)));
    Aggregation aggregation = new Aggregation(
        List.of("region"),
        List.of(new Aggregation.Metric(Aggregation.Operation.SUM, "amount"),
            new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)));
    return new Spec(
        41L,
        new PreviewRequest(sampleContext(), fields, filters, sort, 50, aggregation),
        new ExecutionStamp(41L, 2L, 3L, 4L,
            new LinkedHashMap<>(Map.of("dataset", 1L, "binding", 2L))));
  }

  /** 独立手工构造的期望 CanonicalQuery（与 sampleSpec 逐项对应，不经适配器）。 */
  private static ApprovalFactSnapshot.CanonicalQuery expectedQuery() {
    Map<String, CanonicalValue> context = new LinkedHashMap<>();
    context.put("environmentId", new CanonicalValue.OfInt(7L));
    context.put("regionKey", new CanonicalValue.OfString("cn-north"));
    context.put("channelKey", new CanonicalValue.OfNull());
    context.put("zoneId", new CanonicalValue.OfInt(3L));
    List<ApprovalFactSnapshot.CanonicalFilter> filters = List.of(
        new ApprovalFactSnapshot.CanonicalFilter("id", "EQ", new CanonicalValue.OfInt(101L), null),
        new ApprovalFactSnapshot.CanonicalFilter("name", "IN", null, List.of(
            new CanonicalValue.OfString("a"), new CanonicalValue.OfString("b"),
            new CanonicalValue.OfString("a"))),
        new ApprovalFactSnapshot.CanonicalFilter("amount", "IS_NULL", null, null),
        new ApprovalFactSnapshot.CanonicalFilter("created_date", "GT",
            new CanonicalValue.OfString("2026-01-01"), null),
        new ApprovalFactSnapshot.CanonicalFilter("active", "EQ",
            new CanonicalValue.OfBool(true), null),
        new ApprovalFactSnapshot.CanonicalFilter("updated_at", "LTE",
            new CanonicalValue.OfInstant(Instant.parse("2026-01-01T00:00:00Z")), null));
    return new ApprovalFactSnapshot.CanonicalQuery(
        context, List.of("id", "name"), filters,
        List.of(new ApprovalFactSnapshot.CanonicalSort("id", true),
            new ApprovalFactSnapshot.CanonicalSort("name", false)),
        new ApprovalFactSnapshot.CanonicalAggregation(List.of("region"), List.of(
            new ApprovalFactSnapshot.CanonicalMetric("SUM", "amount"),
            new ApprovalFactSnapshot.CanonicalMetric("COUNT_ROWS", null))),
        50L, 41L, 2L, 3L, 4L, Map.of("dataset", 1L, "binding", 2L));
  }

  private static ApprovalFactSnapshot snapshot(ApprovalFactSnapshot.CanonicalQuery query) {
    return new ApprovalFactSnapshot(101L, "owner-a", null, 11L, 3L, 41L, query,
        "policy-stamp", ExportFormat.CSV, new ApprovalBudget(1000L, 2048L), "req-key", "rules-v1");
  }

  private static String fingerprint(ApprovalFactSnapshot.CanonicalQuery query) {
    return new ApprovalFingerprintCalculator().fingerprint(snapshot(query));
  }

  /** 计数恶意对象：任何 toString 调用都会留下证据。 */
  static final class CountingValue {
    int calls;

    @Override public String toString() {
      calls++;
      return "secret-sentinel-" + calls;
    }
  }

  static final class UnknownNumber extends Number {
    int calls;

    @Override public String toString() { calls++; return "secret-number"; }
    @Override public int intValue() { throw new IllegalStateException(); }
    @Override public long longValue() { throw new IllegalStateException(); }
    @Override public float floatValue() { throw new IllegalStateException(); }
    @Override public double doubleValue() { throw new IllegalStateException(); }
  }

  static final class MutableBigInteger extends BigInteger {
    MutableBigInteger(String value) { super(value); }
  }

  static final class MutableBigDecimal extends BigDecimal {
    MutableBigDecimal(String value) { super(value); }
  }

  // ---- 五.1 完整样本独立对照 + 真实指纹入口 ----

  @Test
  void fullSampleMatchesIndependentlyConstructedQueryAndFingerprint() {
    ApprovalFactSnapshot.CanonicalQuery actual =
        ApprovalQuerySnapshotFactory.create(sampleSpec(), metadata());
    ApprovalFactSnapshot.CanonicalQuery expected = expectedQuery();
    assertThat(actual).isEqualTo(expected);
    // 逐项比对（record 相等之外再核对关键成员类型）
    assertThat(actual.context()).containsExactlyEntriesOf(expected.context());
    assertThat(actual.fields()).containsExactlyElementsOf(expected.fields());
    assertThat(actual.filters()).containsExactlyElementsOf(expected.filters());
    assertThat(actual.sort()).containsExactlyElementsOf(expected.sort());
    assertThat(actual.aggregation()).isEqualTo(expected.aggregation());
    assertThat(actual.limit()).isEqualTo(50L);
    assertThat(actual.datasetId()).isEqualTo(41L);
    assertThat(actual.routeId()).isEqualTo(2L);
    assertThat(actual.bindingId()).isEqualTo(3L);
    assertThat(actual.connectionId()).isEqualTo(4L);
    assertThat(actual.versions()).containsExactlyEntriesOf(Map.of("dataset", 1L, "binding", 2L));
    // 送真实指纹入口：期望指纹由手工构造查询计算，不经适配器
    assertThat(fingerprint(actual)).isEqualTo(fingerprint(expected));
  }

  @Test
  void contextEncodesExactlyFourFixedSlotsWithNullSemantics() {
    ApprovalFactSnapshot.CanonicalQuery query =
        ApprovalQuerySnapshotFactory.create(sampleSpec(), metadata());
    assertThat(query.context().keySet()).containsExactlyInAnyOrder(
        "environmentId", "regionKey", "channelKey", "zoneId");
    assertThat(query.context().get("environmentId"))
        .isEqualTo(new CanonicalValue.OfInt(7L));
    assertThat(query.context().get("regionKey"))
        .isEqualTo(new CanonicalValue.OfString("cn-north"));
    assertThat(query.context().get("channelKey")).isEqualTo(new CanonicalValue.OfNull());
    assertThat(query.context().get("zoneId")).isEqualTo(new CanonicalValue.OfInt(3L));
    // null 与空串不混同：regionKey null（OfNull）与 ""（OfString）指纹不同
    Spec nullSlot = withRegionKey(sampleSpec(), null);
    Spec emptySlot = withRegionKey(sampleSpec(), "");
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(nullSlot, metadata())))
        .isNotEqualTo(fingerprint(ApprovalQuerySnapshotFactory.create(emptySlot, metadata())));
    assertThat(ApprovalQuerySnapshotFactory.create(emptySlot, metadata()).context().get("regionKey"))
        .isEqualTo(new CanonicalValue.OfString(""));
    assertThat(ApprovalQuerySnapshotFactory.create(nullSlot, metadata()).context().get("regionKey"))
        .isEqualTo(new CanonicalValue.OfNull());
  }

  private static Spec withRegionKey(Spec spec, String regionKey) {
    Context old = spec.definition().context();
    return new Spec(spec.datasetId(),
        new PreviewRequest(new Context(old.environmentId(), regionKey, old.channelKey(),
            old.zoneId()), spec.definition().fields(), spec.definition().filters(),
            spec.definition().sort(), spec.definition().limit(),
            spec.definition().aggregation()),
        spec.stamp());
  }

  // ---- 五.2 有序成员、limit、执行戳身份与版本 ----

  @Test
  void representativeMemberChangesChangeFingerprint() {
    List<String> base = List.of(fingerprint(ApprovalQuerySnapshotFactory.create(sampleSpec(), metadata())));
    assertThat(base).hasSize(1);
    // 排序换位
    Spec swappedSort = sampleSpec();
    swappedSort.definition().sort().set(0, new Sort("name", true));
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(swappedSort, metadata())))
        .isNotEqualTo(base.get(0));
    // 过滤换位
    Spec swappedFilters = sampleSpec();
    var filters = swappedFilters.definition().filters();
    var first = filters.get(0);
    filters.set(0, filters.get(1));
    filters.set(1, first);
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(swappedFilters, metadata())))
        .isNotEqualTo(base.get(0));
    // limit 变化
    Spec limitChanged = sampleSpec();
    var d = limitChanged.definition();
    limitChanged = new Spec(41L, new PreviewRequest(d.context(), d.fields(), d.filters(),
        d.sort(), 51, d.aggregation()), limitChanged.stamp());
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(limitChanged, metadata())))
        .isNotEqualTo(base.get(0));
    // 投影变化
    Spec fieldChanged = sampleSpec();
    fieldChanged.definition().fields().set(1, "amount");
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(fieldChanged, metadata())))
        .isNotEqualTo(base.get(0));
  }

  @Test
  void stampIdentityAndVersionValueChangesChangeFingerprintButInsertionOrderIsStable() {
    String base = fingerprint(ApprovalQuerySnapshotFactory.create(sampleSpec(), metadata()));
    // routeId 变化
    Spec routeChanged = sampleSpec();
    routeChanged = new Spec(41L, routeChanged.definition(),
        new ExecutionStamp(41L, 99L, 3L, 4L, routeChanged.stamp().versions()));
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(routeChanged, metadata())))
        .isNotEqualTo(base);
    // 版本值变化
    Spec versionChanged = sampleSpec();
    Map<String, Long> changedVersions =
        new LinkedHashMap<>(Map.of("dataset", 1L, "binding", 3L));
    versionChanged = new Spec(41L, versionChanged.definition(),
        new ExecutionStamp(41L, 2L, 3L, 4L, changedVersions));
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(versionChanged, metadata())))
        .isNotEqualTo(base);
    // map 插入序变化：同条目稳定
    Spec reordered = sampleSpec();
    Map<String, Long> reversed = new LinkedHashMap<>();
    reversed.put("binding", 2L);
    reversed.put("dataset", 1L);
    reordered = new Spec(41L, reordered.definition(),
        new ExecutionStamp(41L, 2L, 3L, 4L, reversed));
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(reordered, metadata())))
        .isEqualTo(base);
  }

  @Test
  void datasetIdMismatchIsNullVersionsAndMissingStructuresAreRejected() {
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(null, metadata()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        new Spec(41L, null, sampleSpec().stamp()), metadata()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        new Spec(41L, sampleSpec().definition(), null), metadata()))
        .isInstanceOf(NullPointerException.class);
    // datasetId 不一致拒绝，不静默挑选
    Spec mismatch = new Spec(40L, sampleSpec().definition(),
        new ExecutionStamp(41L, 2L, 3L, 4L, sampleSpec().stamp().versions()));
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(mismatch, metadata()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("datasetId");
    // versions null 拒绝；显式空 map 合法
    Spec nullVersions = new Spec(41L, sampleSpec().definition(),
        new ExecutionStamp(41L, 2L, 3L, 4L, null));
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(nullVersions, metadata()))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("versions");
    Spec emptyVersions = new Spec(41L, new PreviewRequest(sampleContext(),
        List.of("id"), new ArrayList<>(), new ArrayList<>(), 10, null),
        new ExecutionStamp(41L, 2L, 3L, 4L, Map.of()));
    ApprovalFactSnapshot.CanonicalQuery query =
        ApprovalQuerySnapshotFactory.create(emptyVersions, metadata());
    assertThat(query.versions()).isEmpty();
    assertThat(query.filters()).isEmpty();
    assertThat(query.sort()).isEmpty();
    assertThat(query.aggregation()).isNull();
    // 结构缺失拒绝
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        new Spec(41L, new PreviewRequest(null, List.of("id"), List.of(), List.of(), 10, null),
            sampleSpec().stamp()), metadata()))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("context");
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        new Spec(41L, new PreviewRequest(sampleContext(), List.of("id"), List.of(), List.of(),
            0, null), sampleSpec().stamp()), metadata()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("limit");
  }

  // ---- 五.3 字段类型规范化 ----

  @Test
  void integerNormalizationIsValueBasedWithExactBounds() {
    // INTEGER raw 字符串 "01" 与数值 1 归一（Integer/Long/字符串同指纹）
    List<Filter> text = List.of(new Filter("id", Operator.EQ, "01"));
    List<Filter> integer = List.of(new Filter("id", Operator.EQ, 1));
    List<Filter> longValue = List.of(new Filter("id", Operator.EQ, 1L));
    Spec t = specWithFilters(text);
    Spec i = specWithFilters(integer);
    Spec l = specWithFilters(longValue);
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(t, metadata())))
        .isEqualTo(fingerprint(ApprovalQuerySnapshotFactory.create(i, metadata())))
        .isEqualTo(fingerprint(ApprovalQuerySnapshotFactory.create(l, metadata())));
    assertThat(ApprovalQuerySnapshotFactory.create(t, metadata()).filters().get(0).value())
        .isEqualTo(new CanonicalValue.OfInt(1L));
    // 精确边界
    assertThat(ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, Long.MAX_VALUE))), metadata())
        .filters().get(0).value()).isEqualTo(new CanonicalValue.OfInt(Long.MAX_VALUE));
    assertThat(ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, Long.MIN_VALUE))), metadata())
        .filters().get(0).value()).isEqualTo(new CanonicalValue.OfInt(Long.MIN_VALUE));
    // 超界拒绝
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, "9223372036854775808"))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static Spec specWithFilters(List<Filter> filters) {
    return new Spec(41L, new PreviewRequest(sampleContext(), List.of("id"), filters,
        List.of(), 10, null), sampleSpec().stamp());
  }

  @Test
  void decimalEquivalenceAndStringFidelityFollowFingerprintContract() {
    // DECIMAL 1.0 / 1.00 / "1.0" 数值等价同指纹（审批归一，非缓存 scale 规则）
    List<Filter> d1 = List.of(new Filter("amount", Operator.EQ, new BigDecimal("1.0")));
    List<Filter> d2 = List.of(new Filter("amount", Operator.EQ, new BigDecimal("1.00")));
    List<Filter> d3 = List.of(new Filter("amount", Operator.EQ, "1.0"));
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(specWithFilters(d1), metadata())))
        .isEqualTo(fingerprint(ApprovalQuerySnapshotFactory.create(specWithFilters(d2), metadata())))
        .isEqualTo(fingerprint(ApprovalQuerySnapshotFactory.create(specWithFilters(d3), metadata())));
    // STRING 字段 "01" 保持文本；与 INTEGER 1 不同类型不同指纹
    List<Filter> s1 = List.of(new Filter("name", Operator.EQ, "01"));
    List<Filter> s2 = List.of(new Filter("name", Operator.EQ, "1"));
    ApprovalFactSnapshot.CanonicalQuery q1 =
        ApprovalQuerySnapshotFactory.create(specWithFilters(s1), metadata());
    assertThat(q1.filters().get(0).value()).isEqualTo(new CanonicalValue.OfString("01"));
    assertThat(fingerprint(q1))
        .isNotEqualTo(fingerprint(ApprovalQuerySnapshotFactory.create(specWithFilters(s2), metadata())));
    // BOOLEAN：字符串 "true" 与 Boolean.TRUE 归一
    List<Filter> b1 = List.of(new Filter("active", Operator.EQ, "true"));
    List<Filter> b2 = List.of(new Filter("active", Operator.EQ, Boolean.TRUE));
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(specWithFilters(b1), metadata())))
        .isEqualTo(fingerprint(ApprovalQuerySnapshotFactory.create(specWithFilters(b2), metadata())));
    // DATE：规范 ISO 日期字符串
    ApprovalFactSnapshot.CanonicalQuery dateQuery = ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("created_date", Operator.EQ, "2026-01-01"))), metadata());
    assertThat(dateQuery.filters().get(0).value())
        .isEqualTo(new CanonicalValue.OfString("2026-01-01"));
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("created_date", Operator.EQ, "2026-13-40"))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    // DATETIME：OfInstant（epochMilli 编码沿用已接受契约）
    ApprovalFactSnapshot.CanonicalQuery dt = ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("updated_at", Operator.EQ, "2026-01-01T00:00:00Z"))),
        metadata());
    assertThat(dt.filters().get(0).value())
        .isEqualTo(new CanonicalValue.OfInstant(Instant.ofEpochMilli(0L).plusSeconds(1767225600L)));
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("updated_at", Operator.EQ, "not-a-time"))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void illegalValuesAndUnknownNumberTypesAreRejectedBeforeQuerySafety() {
    // null / 容器 / 任意对象
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, null))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, List.of(1)))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, Map.of("a", 1)))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, new Object()))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    // 未知 Number / Atomic / 可继承 BigInteger/BigDecimal 子类：QuerySafety 之前拒绝，零 toString
    UnknownNumber unknown = new UnknownNumber();
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, unknown))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(unknown.calls).isZero();
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, new AtomicLong(1)))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    MutableBigInteger bigInteger = new MutableBigInteger("1");
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, bigInteger))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(bigInteger.toString()).isEqualTo("1");
    MutableBigDecimal bigDecimal = new MutableBigDecimal("1.5");
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("amount", Operator.EQ, bigDecimal))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(bigDecimal.toPlainString()).isEqualTo("1.5");
    // 浮点非有限值拒绝；合法有限浮点对照
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("amount", Operator.EQ, Double.NaN))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("amount", Operator.EQ, Float.POSITIVE_INFINITY))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("amount", Operator.EQ, 1.5d))), metadata())
        .filters().get(0).value()).isEqualTo(new CanonicalValue.OfDecimal(new BigDecimal("1.5")));
  }

  @Test
  void inCandidatesPreserveOrderDuplicatesAndRejectInvalidContainers() {
    List<Object> raw = new ArrayList<>(List.of("b", "a", "b"));
    ApprovalFactSnapshot.CanonicalQuery query = ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("name", Operator.IN, raw))), metadata());
    ApprovalFactSnapshot.CanonicalFilter filter = query.filters().get(0);
    assertThat(filter.operator()).isEqualTo("IN");
    assertThat(filter.value()).isNull();
    assertThat(filter.candidates()).containsExactly(
        new CanonicalValue.OfString("b"), new CanonicalValue.OfString("a"),
        new CanonicalValue.OfString("b"));
    // 候选次序变化 → 指纹变化
    List<Object> reversed = new ArrayList<>(List.of("a", "b", "b"));
    assertThat(fingerprint(query)).isNotEqualTo(fingerprint(
        ApprovalQuerySnapshotFactory.create(specWithFilters(List.of(new Filter("name", Operator.IN, reversed))), metadata())));
    // 空/非 List 候选拒绝
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("name", Operator.IN, new ArrayList<>()))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("name", Operator.IN, "a"))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    // IN 候选中 null 元素拒绝
    List<Object> withNull = new ArrayList<>();
    withNull.add("a");
    withNull.add(null);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("name", Operator.IN, withNull))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void isNullAndNotNullNeverTouchIgnoredRawValue() {
    CountingValue evil = new CountingValue();
    List<Filter> filters = List.of(
        new Filter("amount", Operator.IS_NULL, evil),
        new Filter("active", Operator.NOT_NULL, evil));
    ApprovalFactSnapshot.CanonicalQuery query =
        ApprovalQuerySnapshotFactory.create(specWithFilters(filters), metadata());
    assertThat(evil.calls).isZero();
    for (ApprovalFactSnapshot.CanonicalFilter filter : query.filters()) {
      assertThat(filter.value()).isNull();
      assertThat(filter.candidates()).isNull();
    }
    // 与 value 为 null 的判空过滤同一快照：被忽略值不进入身份
    ApprovalFactSnapshot.CanonicalQuery withNullValue = ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(
            new Filter("amount", Operator.IS_NULL, null),
            new Filter("active", Operator.NOT_NULL, null))), metadata());
    assertThat(fingerprint(query)).isEqualTo(fingerprint(withNullValue));
  }

  // ---- 元数据与字段存在性 ----

  @Test
  void metadataProblemsAreRejected() {
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(sampleSpec(), null))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(sampleSpec(), List.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(sampleSpec(),
        List.of(new Field("id", ValueType.INTEGER, true),
            new Field("id", ValueType.STRING, true))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("重复");
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(sampleSpec(),
        List.of(new Field("id", null, true))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("类型");
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(sampleSpec(),
        Arrays.asList((Field) null)))
        .isInstanceOf(NullPointerException.class);
    // 过滤字段 OBJECT/ARRAY/UNKNOWN 拒绝
    for (String name : List.of("tags", "payload", "mystery")) {
      assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
          specWithFilters(List.of(new Filter(name, Operator.EQ, "x"))), metadata()))
          .isInstanceOf(IllegalArgumentException.class);
    }
    // 引用字段缺失拒绝（过滤/投影/排序）
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("ghost", Operator.EQ, "x"))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        new Spec(41L, new PreviewRequest(sampleContext(), List.of("ghost"),
            new ArrayList<>(), new ArrayList<>(), 10, null), sampleSpec().stamp()), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        new Spec(41L, new PreviewRequest(sampleContext(), List.of("id"), new ArrayList<>(),
            List.of(new Sort("ghost", true)), 10, null), sampleSpec().stamp()), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ---- 聚合 ----

  @Test
  void countRowsFieldNormalizesToNullAndOtherMetricsKeepRequiredField() {
    Aggregation countRows = new Aggregation(List.of("region"),
        List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)));
    ApprovalFactSnapshot.CanonicalQuery query = ApprovalQuerySnapshotFactory.create(
        specWithAggregation(countRows), metadata());
    assertThat(query.aggregation().metrics().get(0))
        .isEqualTo(new ApprovalFactSnapshot.CanonicalMetric("COUNT_ROWS", null));
    Aggregation countRowsBlank = new Aggregation(List.of("region"),
        List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, "  ")));
    assertThat(ApprovalQuerySnapshotFactory.create(specWithAggregation(countRowsBlank), metadata())
        .aggregation().metrics().get(0).field()).isNull();
    // 其他指标缺字段拒绝
    Aggregation sumNoField = new Aggregation(List.of("region"),
        List.of(new Aggregation.Metric(Aggregation.Operation.SUM, null)));
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithAggregation(sumNoField), metadata()))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("指标字段名");
    Aggregation nullOperation = new Aggregation(List.of("region"),
        List.of(new Aggregation.Metric(null, "amount")));
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithAggregation(nullOperation), metadata()))
        .isInstanceOf(NullPointerException.class);
  }

  // ---- R2：COUNT_ROWS 非空白 field 受控拒绝（V01 H20-QUERY-SNAPSHOT-COUNT-ROWS-01 反例移植） ----

  @Test
  void countRowsNonBlankFieldIsRejectedBeforeCanonicalMetricWithSentinelHygiene() {
    // 与真实 Aggregation.validate 字段规则对照：非空白 field（真实存在字段、未知字段、敏感哨兵代表）均拒绝
    for (String nonBlank : List.of("id", "ghost", "TOPSECRET-FIELD-01")) {
      Aggregation.Metric metric =
          new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, nonBlank);
      assertThatThrownBy(() -> new Aggregation(List.of("region"), List.of(metric))
          .validate(metadata(), ConnectorType.MYSQL))
          .isInstanceOf(IllegalArgumentException.class);
      // 适配器在产出 CanonicalMetric 前受控拒绝；消息/cause/默认 toString 不回显 field 哨兵
      assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
          specWithAggregation(new Aggregation(List.of("region"), List.of(metric))), metadata()))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("COUNT_ROWS")
          .satisfies(e -> assertThat(String.valueOf(e)).doesNotContain(nonBlank))
          .satisfies(e -> assertThat(
              e.getCause() == null || !String.valueOf(e.getCause()).contains(nonBlank)).isTrue());
    }
    // 真实契约接受合法形态对照：null 与空白 field 可通过 Aggregation.validate
    new Aggregation(List.of("region"),
        List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)))
        .validate(metadata(), ConnectorType.MYSQL);
    new Aggregation(List.of("region"),
        List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, "  ")))
        .validate(metadata(), ConnectorType.MYSQL);
    // 合法三种形态（null/空串/空白）归一为 null，同 CanonicalMetric 同指纹
    ApprovalFactSnapshot.CanonicalQuery nullField = ApprovalQuerySnapshotFactory.create(
        specWithAggregation(new Aggregation(List.of("region"),
            List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)))), metadata());
    ApprovalFactSnapshot.CanonicalQuery emptyField = ApprovalQuerySnapshotFactory.create(
        specWithAggregation(new Aggregation(List.of("region"),
            List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, "")))), metadata());
    ApprovalFactSnapshot.CanonicalQuery blankField = ApprovalQuerySnapshotFactory.create(
        specWithAggregation(new Aggregation(List.of("region"),
            List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, "  ")))), metadata());
    for (ApprovalFactSnapshot.CanonicalQuery query : List.of(nullField, emptyField, blankField)) {
      assertThat(query.aggregation().metrics().get(0))
          .isEqualTo(new ApprovalFactSnapshot.CanonicalMetric("COUNT_ROWS", null));
    }
    assertThat(fingerprint(nullField))
        .isEqualTo(fingerprint(emptyField))
        .isEqualTo(fingerprint(blankField));
  }

  private static Spec specWithAggregation(Aggregation aggregation) {
    return new Spec(41L, new PreviewRequest(sampleContext(), List.of("id", "region"),
        new ArrayList<>(), new ArrayList<>(), 10, aggregation), sampleSpec().stamp());
  }

  // ---- 五.4 所有权 ----

  @Test
  void sourceMutationDoesNotChangeSnapshotAndOutputContainersRejectWrites() {
    Spec spec = sampleSpec();
    ApprovalFactSnapshot.CanonicalQuery query =
        ApprovalQuerySnapshotFactory.create(spec, metadata());
    String before = fingerprint(query);
    // 来源变化：IN 候选、投影、过滤、排序、版本 map
    ((ArrayList<String>) (Object) spec.definition().filters().get(1).value()).set(0, "mutated");
    spec.definition().fields().set(0, "amount");
    spec.definition().filters().remove(0);
    spec.definition().sort().clear();
    spec.stamp().versions().put("dataset", 99L);
    assertThat(fingerprint(query)).isEqualTo(before);
    assertThat(query).isEqualTo(expectedQuery());
    // 输出容器写入拒绝
    assertThatThrownBy(() -> query.fields().add("amount"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> query.filters().add(query.filters().get(0)))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> query.sort().add(new ApprovalFactSnapshot.CanonicalSort("id", true)))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> query.context().put("zoneId", new CanonicalValue.OfNull()))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> query.versions().put("extra", 1L))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> query.filters().get(1).candidates().add(new CanonicalValue.OfNull()))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  // ---- UTF-8 与异常卫生 ----

  @Test
  void loneSurrogatesAreRejectedAndSupplementaryCharactersPreserved() {
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("name", Operator.EQ, "bad\uD800tail"))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("name", Operator.EQ, "bad\uDC00tail"))), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        withRegionKey(sampleSpec(), "\uDC00"), metadata()))
        .isInstanceOf(IllegalArgumentException.class);
    // 合法补充平面字符保真：同输入稳定、异输入不同
    Spec clef = withRegionKey(sampleSpec(), "𝄞-key");
    String first = fingerprint(ApprovalQuerySnapshotFactory.create(clef, metadata()));
    assertThat(fingerprint(ApprovalQuerySnapshotFactory.create(
        withRegionKey(sampleSpec(), "𝄞-key"), metadata()))).isEqualTo(first);
    assertThat(first).isNotEqualTo(fingerprint(ApprovalQuerySnapshotFactory.create(
        withRegionKey(sampleSpec(), "c-key"), metadata())));
  }

  @Test
  void exceptionMessagesDoNotLeakRawFilterValues() {
    String sentinel = "TOPSECRET-VALUE-01";
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, sentinel))), metadata()))
        .isInstanceOf(IllegalArgumentException.class)
        .satisfies(e -> assertThat(String.valueOf(e)).doesNotContain(sentinel));
    CountingValue evil = new CountingValue();
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("id", Operator.EQ, evil))), metadata()))
        .isInstanceOf(IllegalArgumentException.class)
        .satisfies(e -> assertThat(String.valueOf(e)).doesNotContain("secret-sentinel"));
    CountingValue inEvil = new CountingValue();
    assertThatThrownBy(() -> ApprovalQuerySnapshotFactory.create(
        specWithFilters(List.of(new Filter("name", Operator.IN, Arrays.asList(inEvil)))),
        metadata()))
        .isInstanceOf(IllegalArgumentException.class)
        .satisfies(e -> assertThat(String.valueOf(e)).doesNotContain("secret-sentinel"));
    assertThat(inEvil.calls).isZero();
  }
}
