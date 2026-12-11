package com.gmweb.queryexecution.approval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 确定性规模估计输入映射定向测试（H20-EXPORT-APPROVAL-FACTS-ADAPTER / R1、R2）。
 *
 * <p>期望值全部独立断言三值类别与数值；覆盖结构确定性 EXACT、有界聚合/固定
 * TOP-N 的合法 UPPER_BOUND、无确定性元数据的 UNKNOWN、定义 limit 与页计数
 * 不得冒充总量、负数/零上界拒绝、形态不匹配上界不借用、极大上界无溢出。
 *
 * <p>R2（H20-FACTS-ADAPTER-HTTP-AGGREGATION-01）：sourceHttp 为显式必需输入，
 * HTTP 源聚合（空分组与有分组）一律 UNKNOWN，不借任何 Bounds；HTTP 非聚合
 * 明细仍按明细形态消费 TOP-N，不被误罚；非 HTTP 源行为全部保持。
 */
class ExportSizeEstimatorTest {

  // ---- 手工构造的规范查询样本（不经适配器生成期望） ----

  /** 明细查询（无聚合）；limit=50 为预览页上限，不是导出总量上界。 */
  private static ApprovalFactSnapshot.CanonicalQuery detailQuery(long limit) {
    return new ApprovalFactSnapshot.CanonicalQuery(
        Map.of("environmentId", new CanonicalValue.OfInt(7L)),
        List.of("id", "name"),
        List.of(),
        List.of(),
        null,
        limit,
        41L, 2L, 3L, 4L,
        Map.of("dataset", 1L));
  }

  /** 无分组全集聚合：结构确定性单行。 */
  private static ApprovalFactSnapshot.CanonicalQuery grouplessQuery() {
    return new ApprovalFactSnapshot.CanonicalQuery(
        Map.of("environmentId", new CanonicalValue.OfInt(7L)),
        List.of("region"),
        List.of(),
        List.of(),
        new ApprovalFactSnapshot.CanonicalAggregation(
            List.of(), List.of(new ApprovalFactSnapshot.CanonicalMetric("COUNT_ROWS", null))),
        50L,
        41L, 2L, 3L, 4L,
        Map.of("dataset", 1L));
  }

  /** 有分组聚合：分组行数数据依赖。 */
  private static ApprovalFactSnapshot.CanonicalQuery groupedQuery() {
    return new ApprovalFactSnapshot.CanonicalQuery(
        Map.of("environmentId", new CanonicalValue.OfInt(7L)),
        List.of("region"),
        List.of(),
        List.of(),
        new ApprovalFactSnapshot.CanonicalAggregation(
            List.of("region"), List.of(new ApprovalFactSnapshot.CanonicalMetric("SUM", "amount"))),
        50L,
        41L, 2L, 3L, 4L,
        Map.of("dataset", 1L));
  }

  // ---- EXACT：结构确定性（非 HTTP 源保持） ----

  @Test
  void grouplessAggregationIsExactOneRow() {
    var estimate = ExportSizeEstimator.estimate(
        grouplessQuery(), ExportSizeEstimator.noBounds(), false);
    assertThat(estimate.rows()).isEqualTo(SizeEstimate.exact(1));
    assertThat(estimate.bytes()).isEqualTo(SizeEstimate.unknown());
  }

  @Test
  void grouplessAggregationIgnoresFixedTopNFact() {
    // 形态不匹配：固定 TOP-N 不适用于聚合读取，结构确定性单行不受影响。
    var bounds = new ExportSizeEstimator.Bounds(null, 500L);
    var estimate = ExportSizeEstimator.estimate(grouplessQuery(), bounds, false);
    assertThat(estimate.rows()).isEqualTo(SizeEstimate.exact(1));
  }

  // ---- 合法 UPPER_BOUND：有界聚合 / 固定 TOP-N（非 HTTP 源保持） ----

  @Test
  void boundedGroupedAggregationYieldsUpperBound() {
    var bounds = new ExportSizeEstimator.Bounds(120L, null);
    var estimate = ExportSizeEstimator.estimate(groupedQuery(), bounds, false);
    assertThat(estimate.rows()).isEqualTo(SizeEstimate.upperBound(120L));
    assertThat(estimate.bytes()).isEqualTo(SizeEstimate.unknown());
  }

  @Test
  void fixedTopNFactBoundsDetailRead() {
    var bounds = new ExportSizeEstimator.Bounds(null, 200L);
    var estimate = ExportSizeEstimator.estimate(detailQuery(50L), bounds, false);
    assertThat(estimate.rows()).isEqualTo(SizeEstimate.upperBound(200L));
  }

  @Test
  void hugeBoundsDoNotOverflow() {
    // 无算术运算：Long.MAX_VALUE 上界原样传递，不产生溢出。
    var grouped = ExportSizeEstimator.estimate(
        groupedQuery(), new ExportSizeEstimator.Bounds(Long.MAX_VALUE, null), false);
    var detail = ExportSizeEstimator.estimate(
        detailQuery(50L), new ExportSizeEstimator.Bounds(null, Long.MAX_VALUE), false);
    assertThat(grouped.rows()).isEqualTo(SizeEstimate.upperBound(Long.MAX_VALUE));
    assertThat(detail.rows()).isEqualTo(SizeEstimate.upperBound(Long.MAX_VALUE));
  }

  // ---- UNKNOWN：无确定性元数据 ----

  @Test
  void groupedAggregationWithoutBoundIsUnknown() {
    var estimate = ExportSizeEstimator.estimate(
        groupedQuery(), ExportSizeEstimator.noBounds(), false);
    assertThat(estimate.rows()).isEqualTo(SizeEstimate.unknown());
  }

  @Test
  void detailReadWithoutTopNFactIsUnknown() {
    var estimate = ExportSizeEstimator.estimate(
        detailQuery(50L), ExportSizeEstimator.noBounds(), false);
    assertThat(estimate.rows()).isEqualTo(SizeEstimate.unknown());
  }

  // ---- R2 反例：HTTP 源聚合一律 UNKNOWN，不借任何 Bounds ----

  @Test
  void httpGrouplessAggregationIsUnknownNotExact() {
    // 空分组聚合 + sourceHttp=true：不得借用数据库源 SQL 的 EXACT(1)。
    var estimate = ExportSizeEstimator.estimate(
        grouplessQuery(), ExportSizeEstimator.noBounds(), true);
    assertThat(estimate.rows()).isEqualTo(SizeEstimate.unknown());
    assertThat(estimate.bytes()).isEqualTo(SizeEstimate.unknown());
  }

  @Test
  void httpGroupedAggregationNeverYieldsUpperBound() {
    // 有分组聚合 + sourceHttp=true：即使提供了分组基数确定性上界，
    // 也不得给 UPPER_BOUND 放行估计。
    var estimate = ExportSizeEstimator.estimate(
        groupedQuery(), new ExportSizeEstimator.Bounds(120L, null), true);
    assertThat(estimate.rows()).isEqualTo(SizeEstimate.unknown());
  }

  @Test
  void httpAggregationNeverSilentlyBorrowsAnyBounds() {
    // 全部上界同时提供（分组基数 + 固定 TOP-N）也不得被 HTTP 聚合静默借用；
    // 未提供上界（noBounds / null）同样保持 UNKNOWN。
    var both = ExportSizeEstimator.estimate(
        grouplessQuery(), new ExportSizeEstimator.Bounds(120L, 500L), true);
    var groupedBoth = ExportSizeEstimator.estimate(
        groupedQuery(), new ExportSizeEstimator.Bounds(120L, 500L), true);
    var none = ExportSizeEstimator.estimate(
        groupedQuery(), ExportSizeEstimator.noBounds(), true);
    var nullBounds = ExportSizeEstimator.estimate(grouplessQuery(), null, true);
    assertThat(both.rows()).isEqualTo(SizeEstimate.unknown());
    assertThat(groupedBoth.rows()).isEqualTo(SizeEstimate.unknown());
    assertThat(none.rows()).isEqualTo(SizeEstimate.unknown());
    assertThat(nullBounds.rows()).isEqualTo(SizeEstimate.unknown());
  }

  @Test
  void httpAggregationIsDeterministicForSameInput() {
    var first = ExportSizeEstimator.estimate(
        groupedQuery(), new ExportSizeEstimator.Bounds(120L, 500L), true);
    var second = ExportSizeEstimator.estimate(
        groupedQuery(), new ExportSizeEstimator.Bounds(120L, 500L), true);
    assertThat(first).isEqualTo(second);
  }

  // ---- R2 正例：HTTP 非聚合明细不被误罚，TOP-N 事实照常消费 ----

  @Test
  void httpDetailReadWithTopNFactStillYieldsUpperBound() {
    // HTTP 非聚合明细读取：修复只针对聚合形态，明细 TOP-N 契约保持。
    var estimate = ExportSizeEstimator.estimate(
        detailQuery(50L), new ExportSizeEstimator.Bounds(null, 200L), true);
    assertThat(estimate.rows()).isEqualTo(SizeEstimate.upperBound(200L));
  }

  @Test
  void httpDetailReadWithoutTopNFactIsUnknown() {
    var estimate = ExportSizeEstimator.estimate(
        detailQuery(50L), ExportSizeEstimator.noBounds(), true);
    assertThat(estimate.rows()).isEqualTo(SizeEstimate.unknown());
  }

  // ---- 首屏/当前页计数不得升级为总量 ----

  @Test
  void definitionLimitNeverMasqueradesAsTotalBound() {
    // limit=200（预览页上限）不充当导出总量：无 TOP-N 事实即 UNKNOWN。
    var estimate = ExportSizeEstimator.estimate(
        detailQuery(200L), ExportSizeEstimator.noBounds(), false);
    assertThat(estimate.rows()).isEqualTo(SizeEstimate.unknown());
    // 即使 limit=1（首屏/首页形态）也不得升级为 EXACT/UPPER_BOUND。
    var single = ExportSizeEstimator.estimate(
        detailQuery(1L), ExportSizeEstimator.noBounds(), false);
    assertThat(single.rows()).isEqualTo(SizeEstimate.unknown());
    // 固定 TOP-N 事实独立于 limit，两者不一致时上界以事实为准，不回退到 limit。
    var bounded = ExportSizeEstimator.estimate(
        detailQuery(1L), new ExportSizeEstimator.Bounds(null, 200L), false);
    assertThat(bounded.rows()).isEqualTo(SizeEstimate.upperBound(200L));
  }

  // ---- 形态不匹配上界拒绝借用（不确定上界转 UNKNOWN） ----

  @Test
  void inapplicableBoundsAreNeverBorrowedAcrossShapes() {
    // 明细读取不借分组基数上界。
    var detail = ExportSizeEstimator.estimate(
        detailQuery(50L), new ExportSizeEstimator.Bounds(120L, null), false);
    assertThat(detail.rows()).isEqualTo(SizeEstimate.unknown());
    // 有分组聚合不借固定 TOP-N 上界。
    var grouped = ExportSizeEstimator.estimate(
        groupedQuery(), new ExportSizeEstimator.Bounds(null, 500L), false);
    assertThat(grouped.rows()).isEqualTo(SizeEstimate.unknown());
  }

  // ---- 负数/零上界拒绝 ----

  @Test
  void negativeOrZeroBoundsAreRejected() {
    assertThatThrownBy(() -> new ExportSizeEstimator.Bounds(-1L, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ExportSizeEstimator.Bounds(null, 0L))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ExportSizeEstimator.Bounds(Long.MIN_VALUE, Long.MIN_VALUE))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ---- 输入纪律 ----

  @Test
  void nullQueryIsRejected() {
    assertThatThrownBy(() ->
        ExportSizeEstimator.estimate(null, ExportSizeEstimator.noBounds(), false))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void nullBoundsTreatedAsNoBounds() {
    var grouped = ExportSizeEstimator.estimate(groupedQuery(), null, false);
    var detail = ExportSizeEstimator.estimate(detailQuery(50L), null, false);
    assertThat(grouped.rows()).isEqualTo(SizeEstimate.unknown());
    assertThat(detail.rows()).isEqualTo(SizeEstimate.unknown());
  }

  @Test
  void estimateIsDeterministicForSameInput() {
    var bounds = new ExportSizeEstimator.Bounds(120L, 200L);
    var first = ExportSizeEstimator.estimate(groupedQuery(), bounds, false);
    var second = ExportSizeEstimator.estimate(groupedQuery(), bounds, false);
    assertThat(first).isEqualTo(second);
  }
}
