package com.gmweb.routing;

import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.ConditionGroup;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.RelativeTime;
import com.gmweb.datasource.TimeBucket;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DatasetDrilldownTest {
  @Test void retainsFiltersAndUsesHalfOpenCalendarBoundsAcrossDaylightSaving() {
    var group = new ConditionGroup(ConditionGroup.Logic.OR, List.of(new Filter("level", Operator.GT, 10)), List.of());
    var scoped = new Filter("name", Operator.NE, "excluded");
    var aggregation = new Aggregation(List.of("createdAt", "name"),
        List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)),
        Map.of("createdAt", new TimeBucket(TimeBucket.Unit.DAY, "America/New_York")));
    var original = new PreviewRequest(new Context(3L, null, null, 12L), List.of("name", "createdAt"),
        List.of(scoped), List.of(), 200, aggregation, group);
    var keys = new LinkedHashMap<String, Object>();
    keys.put("createdAt", "2026-03-08T05:00:00Z");
    keys.put("name", null);

    var detail = DatasetDrilldown.detail(original, keys, ConnectorType.TIMESCALEDB, List.of());

    assertThat(detail.filters()).containsExactly(scoped,
        new Filter("createdAt", Operator.GTE, "2026-03-08T05:00:00Z"),
        new Filter("createdAt", Operator.LT, "2026-03-09T04:00:00Z"),
        new Filter("name", Operator.IS_NULL, null));
    assertThat(detail.context()).isSameAs(original.context());
    assertThat(detail.filterGroup()).isSameAs(group);
    assertThat(detail.fields()).isEqualTo(original.fields());
    assertThat(detail.aggregation()).isNull();
    assertThat(detail.limit()).isEqualTo(50);
    assertThatThrownBy(() -> DatasetDrilldown.detail(original, Map.of("name", "NULL"), ConnectorType.TIMESCALEDB, List.of()))
        .hasMessageContaining("全部原始键");
    keys.put("createdAt", "2026-03-08T06:00:00Z");
    assertThatThrownBy(() -> DatasetDrilldown.detail(original, keys, ConnectorType.TIMESCALEDB, List.of()))
        .hasMessageContaining("边界不一致");
  }

  @Test void searchGroupsUseOneBoundedPredicateForEachDateKey() {
    var aggregation = new Aggregation(List.of("daily", "exact", "enabled"),
        List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)),
        Map.of("daily", new TimeBucket(TimeBucket.Unit.DAY, "America/New_York")));
    var original = new PreviewRequest(new Context(null, null, null, null), List.of("name"),
        List.of(), List.of(), 200, aggregation);
    var metadata = List.of(new Field("daily", ValueType.DATETIME, true), new Field("exact", ValueType.DATETIME, true),
        new Field("enabled", ValueType.BOOLEAN, true));
    var group = new LinkedHashMap<String, Object>();
    group.put("daily", "2026-03-08T05:00:00Z");
    group.put("exact", "2026-03-08T15:27:03.459Z");
    group.put("enabled", 1);

    var detail = DatasetDrilldown.detail(original, group, ConnectorType.ELASTICSEARCH, metadata);
    assertThat(detail.filters()).hasSize(3);
    assertThat(detail.filters().get(0).requireTimeBounds()).isEqualTo(new RelativeTime.Bounds(
        Instant.parse("2026-03-08T05:00:00Z"), Instant.parse("2026-03-09T04:00:00Z")));
    assertThat(detail.filters().get(1).requireTimeBounds()).isEqualTo(new RelativeTime.Bounds(
        Instant.parse("2026-03-08T15:27:03.459Z"), Instant.parse("2026-03-08T15:27:03.460Z")));
    assertThat(detail.filters().get(2)).isEqualTo(new Filter("enabled", Operator.EQ, true));

    group.put("exact", null);
    assertThat(DatasetDrilldown.detail(original, group, ConnectorType.ELASTICSEARCH, metadata).filters().get(1))
        .isEqualTo(new Filter("exact", Operator.IS_NULL, null));
  }
}
