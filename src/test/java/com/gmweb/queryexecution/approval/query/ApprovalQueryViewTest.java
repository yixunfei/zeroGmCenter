package com.gmweb.queryexecution.approval.query;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.ConditionGroup;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.queryexecution.ExecutionContract;
import com.gmweb.queryexecution.approval.ApprovalReason;
import com.gmweb.queryexecution.approval.ApprovalSummary;
import com.gmweb.queryexecution.approval.ApprovalSummaryCodec;
import com.gmweb.queryexecution.approval.ExportFormat;
import com.gmweb.queryexecution.approval.FieldExportProfile;
import com.gmweb.queryexecution.approval.ScopeCategory;
import com.gmweb.routing.RoutingContract;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 只读投影的纯单测（H20-EXPORT-APPROVAL-HTTP-QUERY-SERVICE / R1）。
 *
 * <p>回答四个最小反例：①无覆盖时序列化结果不含被隐藏哨兵值，但 field/operator/valueKind/
 * valueLength/candidateCount 仍在；②有覆盖时原值可见；③摘要四态由严格 codec 与“未知 schema
 * 的合法对象”分界，不放宽 codec；④完整性只由五列非空决定、warnings 固定顺序。
 *
 * <p>非目标：SQL/HTTP/授权分支（由 H2 定向组覆盖）。
 */
class ApprovalQueryViewTest {

  private static final String SENTINEL = "SENTINEL-7f3a9c";
  private static final String FINGERPRINT = "0123456789abcdef".repeat(4);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static ExecutionContract.Spec spec() {
    RoutingContract.PreviewRequest definition =
        new RoutingContract.PreviewRequest(
            new RoutingContract.Context(1L, "region-a", "channel-a", 3L),
            List.of("player_id", "status"),
            List.of(
                new Filter("status", Operator.EQ, SENTINEL),
                new Filter("player_id", Operator.IN, List.of(1, 2, 3)),
                new Filter("note", Operator.IS_NULL, null)),
            List.of(new Sort("player_id", false)),
            100,
            new Aggregation(List.of("status"), List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null))));
    return new ExecutionContract.Spec(
        9L,
        definition,
        new RoutingContract.ExecutionStamp(9L, 11L, 13L, 17L, Map.of("dataset", 2L, "route", 4L)));
  }

  private static ApprovalSummary summary() {
    return new ApprovalSummary(
        new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, 5000),
        new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, 4_000_000),
        List.of(ApprovalReason.SENSITIVE_FIELDS, ApprovalReason.SIZE_UNKNOWN),
        FieldExportProfile.SENSITIVE_OR_MASKED,
        ScopeCategory.SELF_SINGLE_GAME,
        true);
  }

  @Test
  void hiddenFilterValuesNeverSerializeButDisclosureShapeRemains() throws Exception {
    FrozenQueryView view = FrozenQueryView.of(spec(), false);
    String payload = MAPPER.writeValueAsString(view);

    assertThat(payload).doesNotContain(SENTINEL);
    assertThat(payload)
        .contains("\"valueRedacted\":true")
        .contains("\"candidateCount\":3")
        .contains("\"valueLength\":" + SENTINEL.length())
        .contains("\"valueKind\":\"STRING\"")
        .contains("\"valueKind\":\"INTEGER\"");

    FrozenQueryView.ScalarFilter status = (FrozenQueryView.ScalarFilter) view.filters().get(0);
    assertThat(status.value()).isNull();
    assertThat(status.valueKind()).isEqualTo(ValueType.STRING);
    assertThat(status.valueLength()).isEqualTo(SENTINEL.length());

    FrozenQueryView.InFilter players = (FrozenQueryView.InFilter) view.filters().get(1);
    assertThat(players.candidates()).isNull();
    assertThat(players.candidateCount()).isEqualTo(3);
    assertThat(players.valueKind()).isEqualTo(ValueType.INTEGER);

    FrozenQueryView.ScalarFilter absent = (FrozenQueryView.ScalarFilter) view.filters().get(2);
    assertThat(absent.operator()).isEqualTo(Operator.IS_NULL);
    assertThat(absent.valueRedacted()).isFalse();
    assertThat(absent.valueLength()).isNull();
  }

  @Test
  void visibleFiltersKeepOriginalValues() throws Exception {
    String payload = MAPPER.writeValueAsString(FrozenQueryView.of(spec(), true));
    assertThat(payload).contains(SENTINEL).contains("\"candidates\":[1,2,3]");
  }

  @Test
  void groupedFilterLeavesUseTheSameDisclosureDecisionAtEveryDepth() throws Exception {
    var base = spec();
    var def = base.definition();
    var group = new ConditionGroup(ConditionGroup.Logic.OR, List.of(),
        List.of(new ConditionGroup(ConditionGroup.Logic.AND, def.filters(), List.of())));
    var grouped = new ExecutionContract.Spec(base.datasetId(), new RoutingContract.PreviewRequest(
        def.context(), def.fields(), List.of(), def.sort(), def.limit(), def.aggregation(), group), base.stamp());
    var hidden = MAPPER.valueToTree(FrozenQueryView.of(grouped, false));
    assertThat(hidden.at("/filterGroup/logic").asText()).isEqualTo("OR");
    assertThat(hidden.at("/filterGroup/groups/0/filters/0/valueRedacted").asBoolean()).isTrue();
    assertThat(hidden.toString()).doesNotContain(SENTINEL);
    assertThat(MAPPER.writeValueAsString(FrozenQueryView.of(grouped, true))).contains(SENTINEL);
  }

  @Test
  void frozenContextAndStampProjectWithoutRecomputation() {
    FrozenQueryView view = FrozenQueryView.of(spec(), false);
    assertThat(view.datasetId()).isEqualTo(9L);
    assertThat(view.previewLimit()).isEqualTo(100);
    assertThat(view.context().environmentId()).isEqualTo(1L);
    assertThat(view.context().zoneId()).isEqualTo(3L);
    assertThat(view.fields()).containsExactly("player_id", "status");
    assertThat(view.sort()).extracting(FrozenQueryView.SortView::field).containsExactly("player_id");
    assertThat(view.stamp().routeId()).isEqualTo(11L);
    assertThat(view.stamp().versions()).containsEntry("route", 4L);
    assertThat(view.aggregation().groups()).containsExactly("status");
    assertThat(view.aggregation().metrics()).hasSize(1);
  }

  @Test
  void summaryStatesFollowStrictCodecBoundaries() {
    assertThat(ApprovalSummaryReading.read(null).status()).isEqualTo(SummaryStatus.UNAVAILABLE);
    assertThat(ApprovalSummaryReading.read("").status()).isEqualTo(SummaryStatus.CORRUPT);
    assertThat(ApprovalSummaryReading.read("   ").status()).isEqualTo(SummaryStatus.CORRUPT);
    assertThat(ApprovalSummaryReading.read("{").status()).isEqualTo(SummaryStatus.CORRUPT);
    assertThat(ApprovalSummaryReading.read("{\"schema\":123}").status())
        .isEqualTo(SummaryStatus.CORRUPT);
    assertThat(ApprovalSummaryReading.read("{\"schema\":\"approval-summary-v1\"}").status())
        .isEqualTo(SummaryStatus.CORRUPT);
    assertThat(ApprovalSummaryReading.read("{\"schema\":\"approval-summary-v2\"}").status())
        .isEqualTo(SummaryStatus.UNSUPPORTED);
    assertThat(ApprovalSummaryReading.read("[]").status()).isEqualTo(SummaryStatus.CORRUPT);

    ApprovalSummaryReading available = ApprovalSummaryReading.read(ApprovalSummaryCodec.encode(summary()));
    assertThat(available.status()).isEqualTo(SummaryStatus.AVAILABLE);
    assertThat(available.summary().schema()).isEqualTo(ApprovalSummaryCodec.SCHEMA);
    assertThat(available.summary().estimate().rows().displayUpper()).isEqualTo(5000);
    assertThat(available.summary().reasons())
        .containsExactly(ApprovalReason.SENSITIVE_FIELDS, ApprovalReason.SIZE_UNKNOWN);
    assertThat(available.summary().formatExecutable()).isTrue();
  }

  @Test
  void overlongSummaryIsCorruptEvenWithUnknownSchema() {
    String padded = "{\"schema\":\"approval-summary-v2\",\"pad\":\"" + "x".repeat(4000) + "\"}";
    assertThat(padded.length()).isGreaterThan(ApprovalSummaryCodec.MAX_LENGTH);
    assertThat(ApprovalSummaryReading.read(padded).status()).isEqualTo(SummaryStatus.CORRUPT);
  }

  @Test
  void completenessUsesFiveColumnsAndFixedWarningOrder() {
    FactsCompleteness complete = FactsCompleteness.of(FINGERPRINT, "rules-v1", ExportFormat.CSV, 1L, 2L);
    assertThat(complete.complete()).isTrue();
    assertThat(complete.warnings()).isEmpty();

    FactsCompleteness none = FactsCompleteness.of(null, null, null, null, null);
    assertThat(none.complete()).isFalse();
    assertThat(none.warnings())
        .containsExactly(
            FactsWarning.RULES_VERSION_MISSING,
            FactsWarning.BUDGET_MISSING,
            FactsWarning.FORMAT_MISSING);

    FactsCompleteness oneBudget = FactsCompleteness.of(FINGERPRINT, "rules-v1", ExportFormat.CSV, 1L, null);
    assertThat(oneBudget.complete()).isFalse();
    assertThat(oneBudget.warnings()).containsExactly(FactsWarning.BUDGET_MISSING);

    FactsCompleteness rulesOnly = FactsCompleteness.of(FINGERPRINT, null, ExportFormat.JSON, 1L, 2L);
    assertThat(rulesOnly.complete()).isFalse();
    assertThat(rulesOnly.warnings()).containsExactly(FactsWarning.RULES_VERSION_MISSING);
  }
}
