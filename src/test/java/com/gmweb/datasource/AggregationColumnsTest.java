package com.gmweb.datasource;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** H04-MYSQL-NUMERIC-READ / C-2：聚合输出列的元数据传递规则。 */
class AggregationColumnsTest {
  static final Field GROUP = new Field("region", ValueType.STRING, null, true);
  static final Field SOURCE_DEC = new Field("amount", ValueType.DECIMAL, "DECIMAL(38,6)", true);
  static final Field SOURCE_NO_NATIVE = new Field("ratio", ValueType.DECIMAL, null, true);
  static final Field SOURCE_INT = new Field("views", ValueType.INTEGER, "BIGINT UNSIGNED", true);

  @Test void countAliasesStayIntegerWithoutNativeType() {
    var aggregation = new Aggregation(List.of("region"), List.of(
        new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null),
        new Aggregation.Metric(Aggregation.Operation.COUNT_DISTINCT, "region")));
    List<Field> columns = aggregation.columns(List.of(GROUP, SOURCE_DEC));
    assertThat(columns).hasSize(3);
    assertThat(columns.get(0)).isEqualTo(GROUP); // group column reuses the source field
    assertThat(columns.get(1).type()).isEqualTo(ValueType.INTEGER);
    assertThat(columns.get(1).nativeType()).isNull();
    assertThat(columns.get(2).type()).isEqualTo(ValueType.INTEGER);
    assertThat(columns.get(2).nativeType()).isNull();
  }

  @Test void decimalMetricCarriesSourceNativeTypeOnlyForDecimalSources() {
    var aggregation = new Aggregation(List.of(), List.of(
        new Aggregation.Metric(Aggregation.Operation.SUM, "amount"),
        new Aggregation.Metric(Aggregation.Operation.AVG, "ratio"),
        new Aggregation.Metric(Aggregation.Operation.MIN, "views"),
        new Aggregation.Metric(Aggregation.Operation.MAX, "amount")));
    List<Field> columns = aggregation.columns(List.of(SOURCE_DEC, SOURCE_NO_NATIVE, SOURCE_INT));
    assertThat(columns).extracting(Field::type).containsOnly(ValueType.DECIMAL);
    assertThat(columns.get(0).name()).isEqualTo(Aggregation.alias(0));
    assertThat(columns.get(0).nativeType()).isEqualTo("DECIMAL(38,6)"); // decimal source passes through
    assertThat(columns.get(1).nativeType()).isNull(); // FLOAT-like source keeps the legacy column
    assertThat(columns.get(2).nativeType()).isNull(); // BIGINT UNSIGNED is not a decimal source
    assertThat(columns.get(3).nativeType()).isEqualTo("DECIMAL(38,6)");
    assertThat(columns.get(3).nullable()).isTrue(); // existing alias semantics unchanged
  }

  @Test void timeBucketsRequireASelectedTimestampAndASupportedTimeZone() {
    var count = List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null));
    var stamp = new Field("stamp", ValueType.DATETIME, true);
    var day = new TimeBucket(TimeBucket.Unit.DAY, "America/New_York");
    var grouped = new Aggregation(List.of("stamp"), count, Map.of("stamp", day));
    grouped.validate(List.of(stamp), ConnectorType.TIMESCALEDB);
    assertThatThrownBy(() -> grouped.validate(List.of(stamp), ConnectorType.MYSQL))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UTC");
    assertThatThrownBy(() -> new Aggregation(List.of("region"), count, Map.of("stamp", day))
        .validate(List.of(GROUP, stamp), ConnectorType.TIMESCALEDB)).hasMessageContaining("已选分组字段");
    assertThatThrownBy(() -> new Aggregation(List.of("region"), count, Map.of("region", day))
        .validate(List.of(GROUP), ConnectorType.TIMESCALEDB)).hasMessageContaining("日期时间字段");
    assertThatThrownBy(() -> new TimeBucket(TimeBucket.Unit.HOUR, "America/New_York"))
        .hasMessageContaining("UTC");
    assertThatThrownBy(() -> new TimeBucket(TimeBucket.Unit.DAY, "UTC'"))
        .hasMessageContaining("IANA");
  }
}
