package com.gmweb.datasource;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gmweb.datasource.DataContract.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;

public record Aggregation(@NotNull @Size(max = 3) List<@NotBlank String> groups,
    @NotEmpty @Size(max = 8) List<@NotNull @Valid Metric> metrics,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) @Size(max = 3)
    Map<@NotBlank String, @NotNull TimeBucket> timeBuckets) {
  public Aggregation {
    timeBuckets = timeBuckets == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(timeBuckets));
  }

  public Aggregation(List<String> groups, List<Metric> metrics) { this(groups, metrics, Map.of()); }

  public enum Operation {
    COUNT_ROWS, COUNT_NON_NULL, COUNT_DISTINCT, SUM, AVG, MIN, MAX;

    public boolean counts() {
      return this == COUNT_ROWS || this == COUNT_NON_NULL || this == COUNT_DISTINCT;
    }
  }
  public record Metric(@NotNull Operation operation, String field) {}
  public static String alias(int index) { return "__gm_metric_" + index; }
  public static String label(Metric metric, int index) {
    String action = switch (metric.operation()) {
      case COUNT_ROWS -> "记录数"; case COUNT_NON_NULL -> "非空计数"; case COUNT_DISTINCT -> "去重计数"; case SUM -> "合计";
      case AVG -> "平均值"; case MIN -> "最小值"; case MAX -> "最大值";
    };
    return "指标" + (index + 1) + "：" + action + (metric.operation() == Operation.COUNT_ROWS ? "" : " " + metric.field());
  }
  public void validate(List<Field> fields, ConnectorType type) {
    if (groups == null || groups.size() > 3 || metrics == null || metrics.isEmpty() || metrics.size() > 8
        || new HashSet<>(groups).size() != groups.size()) throw new IllegalArgumentException("请选择最多 3 个分组和 1–8 个指标");
    if (type == ConnectorType.HTTP_JSON) throw new IllegalArgumentException("此 API 尚未声明全量读取，不能计算完整聚合");
    for (String name : groups) {
      Field field = QuerySafety.requireProjectable(QuerySafety.field(fields, name));
      if (name.startsWith("__gm_metric_") || Set.of(ValueType.ARRAY, ValueType.OBJECT, ValueType.UNKNOWN).contains(field.type()))
        throw new IllegalArgumentException("分组字段必须为支持的标量字段");
    }
    validateTimeBuckets(fields);
    if (!timeBuckets.isEmpty() && TimeBucket.support(type) == TimeBucket.Support.UTC_ONLY
        && timeBuckets.values().stream().anyMatch(bucket -> !TimeBucket.UTC.equals(bucket.timeZone())))
      throw new IllegalArgumentException("当前数据源的时间分桶使用 UTC");
    for (Metric metric : metrics) {
      if (metric == null || metric.operation() == null) throw new IllegalArgumentException("请选择指标类型");
      if (metric.operation() == Operation.COUNT_ROWS) {
        if (metric.field() != null && !metric.field().isBlank()) throw new IllegalArgumentException("记录数不需要指定字段");
        continue;
      }
      Field field = QuerySafety.requireProjectable(QuerySafety.field(fields, metric.field()));
      if (type == ConnectorType.ELASTICSEARCH && metric.operation() == Operation.COUNT_DISTINCT)
        throw new IllegalArgumentException("Elasticsearch 去重聚合为近似值，当前精确指标模式不支持，请使用分析库");
      if (metric.operation().counts()) {
        if (Set.of(ValueType.OBJECT, ValueType.ARRAY, ValueType.UNKNOWN).contains(field.type()))
          throw new IllegalArgumentException("非空计数和去重计数仅支持标量字段: " + field.name());
      } else if (!Set.of(ValueType.INTEGER, ValueType.DECIMAL).contains(field.type()))
        throw new IllegalArgumentException("合计、平均、最小和最大指标需要数值字段");
    }
  }

  public void validateTimeBuckets(List<Field> fields) {
    for (var entry : timeBuckets.entrySet()) {
      if (entry.getKey() == null || !groups.contains(entry.getKey()) || entry.getValue() == null)
        throw new IllegalArgumentException("时间分桶必须配置在已选分组字段上");
      if (QuerySafety.field(fields, entry.getKey()).type() != ValueType.DATETIME)
        throw new IllegalArgumentException("时间分桶需要日期时间字段");
    }
  }
  public List<Field> columns(List<Field> metadata) {
    List<Field> result = new ArrayList<>(groups.stream().map(name -> QuerySafety.field(metadata, name)).toList());
    for (int i = 0; i < metrics.size(); i++) {
      Metric metric = metrics.get(i);
      if (metric.operation().counts())
        result.add(new Field(alias(i), ValueType.INTEGER, null, true));
      else {
        // H04-MYSQL-NUMERIC-READ C-2': a decimal source nativeType identifies DECIMAL provenance
        // for plain-string scale output only; never a setScale/truncation contract. Result scale
        // stays whatever the driver's BigDecimal carries.
        Field source = metric.field() == null ? null : QuerySafety.field(metadata, metric.field());
        String nativeType = source != null && source.nativeType() != null
            && source.nativeType().startsWith("DECIMAL(") ? source.nativeType() : null;
        result.add(new Field(alias(i), ValueType.DECIMAL, nativeType, true));
      }
    }
    return result;
  }
}
