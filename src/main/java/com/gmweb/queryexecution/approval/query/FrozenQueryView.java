package com.gmweb.queryexecution.approval.query;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.TimeBucket;
import com.gmweb.datasource.ConditionGroup;
import com.gmweb.datasource.RelativeTime;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.queryexecution.ExecutionContract;
import com.gmweb.routing.RoutingContract;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * {@code spec_json} 的只读投影（R3 §3.2）。
 *
 * <p>只用 Jackson 反序列化 + 内存映射：不调用 question/planner/字段策略/估计器/导出策略，
 * 不重算规范字节或指纹，不查源数据。
 *
 * <p>值披露（§4.6）：{@code valuesVisible=false} 时标量 {@code value} 与 IN {@code candidates}
 * 一律置空，只保留 {@code field}/{@code operator}/{@code valueKind} 与
 * {@code valueLength}/{@code candidateCount}；因此序列化结果不含被隐藏的值。
 */
public record FrozenQueryView(
    long datasetId,
    QueryContext context,
    List<String> fields,
    List<FilterView> filters,
    List<SortView> sort,
    AggregationView aggregation,
    int previewLimit,
    StampView stamp,
    @JsonInclude(JsonInclude.Include.NON_NULL) FilterGroupView filterGroup) {

  public FrozenQueryView {
    fields = List.copyOf(fields);
    filters = List.copyOf(filters);
    sort = List.copyOf(sort);
  }

  /** 冻结上下文；整段缺失时为 null（不伪造 id）。 */
  public record QueryContext(Long environmentId, String regionKey, String channelKey, Long zoneId) {}

  public record SortView(String field, boolean descending) {}

  /** 受理时持久化的执行戳；只回显，不重算版本映射。 */
  public record StampView(
      long datasetId, long routeId, long bindingId, long connectionId, Map<String, Long> versions) {
    public StampView {
      versions = Map.copyOf(versions);
    }
  }

  public record AggregationView(List<String> groups, List<MetricView> metrics,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, TimeBucket> timeBuckets) {
    public AggregationView {
      groups = List.copyOf(groups);
      metrics = List.copyOf(metrics);
      timeBuckets = Map.copyOf(timeBuckets);
    }
  }

  public record MetricView(Aggregation.Operation operation, String field) {}

  public record FilterGroupView(ConditionGroup.Logic logic, List<FilterView> filters, List<FilterGroupView> groups,
      @JsonInclude(JsonInclude.Include.NON_NULL) String nestedScopeField) {}

  public sealed interface FilterView permits ScalarFilter, InFilter, RelativeTimeFilter {}

  public record ScalarFilter(
      String field,
      Operator operator,
      Object value,
      boolean valueRedacted,
      ValueType valueKind,
      Integer valueLength)
      implements FilterView {}

  public record InFilter(
      String field,
      Operator operator,
      List<Object> candidates,
      boolean valueRedacted,
      ValueType valueKind,
      Integer candidateCount)
      implements FilterView {
    public InFilter {
      candidates =
          candidates == null
              ? null
              : Collections.unmodifiableList(new ArrayList<>(candidates));
    }
  }

  public record RelativeTimeFilter(String field, Operator operator, boolean valueRedacted, ValueType valueKind,
      @JsonInclude(JsonInclude.Include.NON_NULL) RelativeTime relativeTime,
      @JsonInclude(JsonInclude.Include.NON_NULL) RelativeTime.Bounds bounds) implements FilterView {}

  /**
   * 投影一次冻结查询；调用方保证 {@code definition} 与 {@code stamp} 非空（否则属于受控损坏）。
   */
  public static FrozenQueryView of(ExecutionContract.Spec spec, boolean valuesVisible) {
    RoutingContract.PreviewRequest definition = spec.definition();
    var windows = spec.relativeTimeBounds().iterator();
    return new FrozenQueryView(
        spec.datasetId(),
        context(definition.context()),
        definition.fields(),
        definition.filters().stream().map(filter -> filter(filter, valuesVisible, windows)).toList(),
        definition.sort().stream()
            .map(sort -> new SortView(sort.field(), sort.descending()))
            .toList(),
        aggregation(definition.aggregation()),
        definition.limit(),
        stamp(spec.stamp()),
        definition.filterGroup() == null ? null : filterGroup(definition.filterGroup(), valuesVisible, windows));
  }

  private static FilterGroupView filterGroup(ConditionGroup group, boolean valuesVisible, Iterator<RelativeTime.Bounds> windows) {
    return new FilterGroupView(group.logic(), group.filters().stream().map(item -> filter(item, valuesVisible, windows)).toList(),
        group.groups().stream().map(child -> filterGroup(child, valuesVisible, windows)).toList(), group.nestedScopeField());
  }

  private static QueryContext context(RoutingContract.Context context) {
    if (context == null) return null;
    return new QueryContext(
        context.environmentId(), context.regionKey(), context.channelKey(), context.zoneId());
  }

  private static FilterView filter(Filter filter, boolean valuesVisible, Iterator<RelativeTime.Bounds> windows) {
    if (filter.operator() == Operator.IN) return inFilter(filter, valuesVisible);
    if (filter.usesRelativeTime()) {
      var bounds = windows.next();
      return new RelativeTimeFilter(filter.field(), filter.operator(), !valuesVisible, ValueType.DATETIME,
          valuesVisible ? filter.relativeTime() : null, valuesVisible ? bounds : null);
    }
    boolean present = filter.value() != null;
    return new ScalarFilter(
        filter.field(),
        filter.operator(),
        valuesVisible ? filter.value() : null,
        !valuesVisible && present,
        valueKind(filter.value()),
        filter.value() instanceof CharSequence text ? text.length() : null);
  }

  private static FilterView inFilter(Filter filter, boolean valuesVisible) {
    List<Object> frozen = null;
    if (filter.value() instanceof Collection<?> collection) {
      frozen = new ArrayList<>(collection.size()); // 允许 null 元素，不做不可变复制
      frozen.addAll(collection);
    }
    return new InFilter(
        filter.field(),
        filter.operator(),
        valuesVisible ? frozen : null,
        !valuesVisible && frozen != null && !frozen.isEmpty(),
        valueKind(firstNonNull(frozen)),
        frozen == null ? null : frozen.size());
  }

  private static Object firstNonNull(List<Object> values) {
    if (values == null) return null;
    for (Object value : values) {
      if (value != null) return value;
    }
    return null;
  }

  /** 由 Java 运行时类型推导值类别（F-5 的源字段类型元数据未持久化）。 */
  private static ValueType valueKind(Object value) {
    if (value == null) return ValueType.UNKNOWN;
    if (value instanceof CharSequence) return ValueType.STRING;
    if (value instanceof Byte
        || value instanceof Short
        || value instanceof Integer
        || value instanceof Long
        || value instanceof BigInteger) return ValueType.INTEGER;
    if (value instanceof Float || value instanceof Double || value instanceof BigDecimal)
      return ValueType.DECIMAL;
    if (value instanceof Boolean) return ValueType.BOOLEAN;
    if (value instanceof LocalDate) return ValueType.DATE;
    if (value instanceof LocalDateTime || value instanceof OffsetDateTime || value instanceof Instant)
      return ValueType.DATETIME;
    if (value instanceof Map<?, ?>) return ValueType.OBJECT;
    if (value instanceof Collection<?> || value.getClass().isArray()) return ValueType.ARRAY;
    return ValueType.UNKNOWN;
  }

  private static AggregationView aggregation(Aggregation aggregation) {
    if (aggregation == null) return null;
    List<String> groups = aggregation.groups() == null ? List.of() : aggregation.groups();
    List<MetricView> metrics =
        aggregation.metrics() == null
            ? List.of()
            : aggregation.metrics().stream()
                .map(metric -> new MetricView(metric.operation(), metric.field()))
                .toList();
    return new AggregationView(groups, metrics, aggregation.timeBuckets());
  }

  private static StampView stamp(RoutingContract.ExecutionStamp stamp) {
    return new StampView(
        stamp.datasetId(),
        stamp.routeId(),
        stamp.bindingId(),
        stamp.connectionId(),
        stamp.versions() == null ? Map.of() : stamp.versions());
  }
}
