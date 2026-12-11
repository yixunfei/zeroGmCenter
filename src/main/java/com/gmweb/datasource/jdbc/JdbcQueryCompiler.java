package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import java.util.*;
import java.util.stream.Collectors;

final class JdbcQueryCompiler {
  private final String quote;
  private final ConnectorType type;
  JdbcQueryCompiler(ConnectorType type) { this.type = type; quote = type == ConnectorType.TIMESCALEDB ? "\"" : "`"; }
  record Query(String sql, List<Object> parameters) {}

  Query compile(ReadRequest request, List<Field> metadata, String namespace) {
    Query query = stream(request, metadata, namespace);
    return new Query(query.sql() + " LIMIT " + (request.limit() + 1), query.parameters());
  }

  Query stream(ReadRequest request, List<Field> metadata, String namespace) {
    QuerySafety.validate(request, metadata);
    List<Object> values = new ArrayList<>();
    Aggregation aggregation = request.aggregation();
    boolean bucketed = aggregation != null && !aggregation.timeBuckets().isEmpty();
    String projection = aggregation == null ? request.fields().stream().map(this::quoted).collect(Collectors.joining(", "))
        : aggregateProjection(aggregation, metadata, values);
    String sql = "SELECT " + projection + " FROM " + quoted(namespace) + "." + quoted(request.object())
        + (bucketed ? " AS gm_source" : "");
    if (request.hasFilters()) {
      java.util.function.Function<Filter, String> compile = filter ->
          predicate(filter, QuerySafety.field(metadata, filter.field()), values, bucketed);
      List<String> conditions = new ArrayList<>();
      request.filters().forEach(filter -> conditions.add(compile.apply(filter)));
      if (request.filterGroup() != null) conditions.add(compileGroup(request.filterGroup(), compile));
      sql += " WHERE " + String.join(" AND ", conditions);
    }
    if (aggregation != null && !aggregation.groups().isEmpty()) {
      sql += " GROUP BY " + groupOrder(aggregation, values);
      sql += " ORDER BY " + groupOrder(aggregation, values);
    } else if (aggregation == null && !request.sort().isEmpty()) sql += " ORDER BY " + request.sort().stream()
        .map(sort -> quoted(sort.field()) + (sort.descending() ? " DESC" : " ASC")).collect(Collectors.joining(", "));
    return new Query(sql, values);
  }

  private static String compileGroup(ConditionGroup group, java.util.function.Function<Filter, String> compile) {
    if (group.logic().nested()) throw new IllegalArgumentException("同元素条件组需要 Elasticsearch 嵌套字段");
    List<String> conditions = new ArrayList<>();
    group.filters().forEach(filter -> conditions.add(compile.apply(filter)));
    group.groups().forEach(child -> conditions.add(compileGroup(child, compile)));
    return "(" + String.join(" " + group.logic().name() + " ", conditions) + ")";
  }

  private String aggregateProjection(Aggregation aggregation, List<Field> metadata, List<Object> values) {
    aggregation.validate(metadata, type);
    boolean bucketed = !aggregation.timeBuckets().isEmpty();
    List<String> projection = new ArrayList<>();
    for (String name : aggregation.groups()) {
      String expression = groupExpression(aggregation, name, values);
      projection.add(bucketed ? expression + " AS " + quoted(name) : expression);
    }
    for (int i = 0; i < aggregation.metrics().size(); i++) {
      var metric = aggregation.metrics().get(i);
      String column = metric.field() == null ? null : sourceColumn(metric.field(), bucketed);
      String expression = switch (metric.operation()) {
        case COUNT_ROWS -> "COUNT(*)";
        case COUNT_NON_NULL -> "COUNT(" + column + ")";
        case COUNT_DISTINCT -> type == ConnectorType.CLICKHOUSE ? "uniqExact(" + column + ")" : "COUNT(DISTINCT " + column + ")";
        case SUM -> "COALESCE(SUM(" + column + "), 0)";
        default -> (type == ConnectorType.CLICKHOUSE ? metric.operation().name().toLowerCase(Locale.ROOT) + "OrNull" : metric.operation().name()) + "(" + column + ")";
      };
      projection.add(expression + " AS " + quoted(Aggregation.alias(i)));
    }
    return String.join(", ", projection);
  }

  private String groupOrder(Aggregation aggregation, List<Object> values) {
    if (aggregation.timeBuckets().isEmpty())
      return aggregation.groups().stream().map(this::quoted).collect(Collectors.joining(", "));
    if (type == ConnectorType.CLICKHOUSE) {
      // ClickHouse supports grouping expressions even when positional arguments are disabled.
      return aggregation.groups().stream().map(name -> groupExpression(aggregation, name, values))
          .collect(Collectors.joining(", "));
    }
    return java.util.stream.IntStream.rangeClosed(1, aggregation.groups().size())
        .mapToObj(Integer::toString).collect(Collectors.joining(", "));
  }

  private String groupExpression(Aggregation aggregation, String name, List<Object> values) {
    String column = sourceColumn(name, !aggregation.timeBuckets().isEmpty());
    TimeBucket bucket = aggregation.timeBuckets().get(name);
    if (bucket == null) return column;
    return switch (type) {
      case MYSQL -> mysqlBucket(column, bucket.unit());
      case TIMESCALEDB -> timescaleBucket(column, bucket, values);
      case CLICKHOUSE -> clickhouseBucket(column, bucket, values);
      default -> throw new IllegalArgumentException("当前数据源不支持时间分桶");
    };
  }

  private static String timescaleBucket(String column, TimeBucket bucket, List<Object> values) {
    // Treat zone-less timestamps as UTC, matching JDBC reads even when the server uses another zone.
    String instant = "CASE pg_typeof(" + column + ") WHEN 'timestamp without time zone'::regtype THEN "
        + column + "::timestamp AT TIME ZONE 'UTC' ELSE " + column + "::timestamptz END";
    values.add("1 " + bucket.unit().name().toLowerCase(Locale.ROOT));
    if (!bucket.unit().calendar()) return "time_bucket(CAST(? AS interval), " + instant + ")";
    values.add(bucket.timeZone());
    return "time_bucket(CAST(? AS interval), " + instant + ", CAST(? AS text))";
  }

  private static String mysqlBucket(String column, TimeBucket.Unit unit) {
    String boundary = switch (unit) {
      case MINUTE -> "DATE_FORMAT(" + column + ", '%Y-%m-%d %H:%i:00')";
      case HOUR -> "DATE_FORMAT(" + column + ", '%Y-%m-%d %H:00:00')";
      case DAY -> "DATE(" + column + ")";
      case WEEK -> "DATE_SUB(DATE(" + column + "), INTERVAL WEEKDAY(" + column + ") DAY)";
      case MONTH -> "DATE_FORMAT(" + column + ", '%Y-%m-01')";
    };
    return "CAST(" + boundary + " AS DATETIME)";
  }

  private static String clickhouseBucket(String column, TimeBucket bucket, List<Object> values) {
    // Keep the DateTime64 range and floor negative fractional seconds before deriving boundaries.
    String truncated = "toDateTime64(" + column + ", 0, 'UTC')";
    String seconds = "subtractSeconds(" + truncated + ", toUInt8(" + column + " < " + truncated + "))";
    if (!bucket.unit().calendar()) {
      int widthMillis = bucket.unit() == TimeBucket.Unit.MINUTE ? 60_000 : 3_600_000;
      String millis = "toUnixTimestamp64Milli(" + seconds + ")";
      return "fromUnixTimestamp64Milli(" + millis + " - positiveModulo(" + millis + ", " + widthMillis + "), 'UTC')";
    }
    String date = "toDate32(toTimeZone(" + seconds + ", ?))";
    values.add(bucket.timeZone());
    String boundary = switch (bucket.unit()) {
      case DAY -> date;
      case WEEK, MONTH -> {
        values.add(bucket.timeZone());
        String dayNumber = bucket.unit() == TimeBucket.Unit.WEEK ? "toDayOfWeek" : "toDayOfMonth";
        yield "subtractDays(" + date + ", " + dayNumber + "(" + date + ") - 1)";
      }
      default -> throw new IllegalArgumentException("未知日历分桶粒度");
    };
    values.add(bucket.timeZone());
    return "toDateTime64(" + boundary + ", 3, ?)";
  }

  private String sourceColumn(String name, boolean bucketed) {
    return (bucketed ? "gm_source." : "") + quoted(name);
  }

  private String predicate(Filter filter, Field field, List<Object> values, boolean bucketed) {
    String column = sourceColumn(filter.field(), bucketed);
    if (filter.operator() == Operator.IS_NULL) return column + " IS NULL";
    if (filter.operator() == Operator.NOT_NULL) return column + " IS NOT NULL";
    if (filter.usesRelativeTime()) {
      var bounds = filter.requireTimeBounds();
      values.add(jdbcValue(field, bounds.startInclusive().toString()));
      values.add(jdbcValue(field, bounds.endExclusive().toString()));
      return "(" + column + " >= " + parameter(field) + " AND " + column + " < " + parameter(field) + ")";
    }
    if (filter.operator() == Operator.IN) {
      List<?> input = (List<?>) filter.value();
      input.forEach(value -> values.add(jdbcValue(field, value)));
      return column + " IN (" + String.join(",", Collections.nCopies(input.size(), parameter(field))) + ")";
    }
    values.add(jdbcValue(field, filter.value()));
    String operator = switch (filter.operator()) {
      case EQ -> " = "; case NE -> " <> "; case GT -> " > "; case GTE -> " >= ";
      case LT -> " < "; case LTE -> " <= ";
      default -> throw new IllegalArgumentException("Unsupported operator");
    };
    return column + operator + parameter(field);
  }

  private String parameter(Field field) {
    // Preserve the instant and fractional precision; JDBC timestamp formatting depends on the JVM zone.
    return type == ConnectorType.CLICKHOUSE && field.type() == ValueType.DATETIME
        ? "parseDateTime64BestEffort(?, 9, 'UTC')" : "?";
  }

  private Object jdbcValue(Field field, Object input) {
    Object value = QuerySafety.value(field, input);
    if (type == ConnectorType.CLICKHOUSE && field.type() == ValueType.DATETIME) return value.toString();
    if (field.type() == ValueType.DATETIME) return java.sql.Timestamp.from(java.time.Instant.parse(value.toString()));
    if (field.type() == ValueType.DATE) return java.sql.Date.valueOf(value.toString());
    return value;
  }

  String quoted(String identifier) {
    if (identifier == null || identifier.isBlank() || identifier.length() > 200 || identifier.indexOf('\0') >= 0)
      throw new IllegalArgumentException("无效字段或对象名称");
    return quote + identifier.replace(quote, quote + quote) + quote;
  }
}
