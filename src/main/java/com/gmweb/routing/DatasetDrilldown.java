package com.gmweb.routing;

import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.QuerySafety;
import com.gmweb.datasource.RelativeTime;
import com.gmweb.datasource.TimeBucket;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.RoutingContract.PreviewPlan;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

final class DatasetDrilldown {
  private DatasetDrilldown() {}

  static boolean supported(PreviewPlan plan, PreviewRequest request) {
    return request.aggregation() != null && !request.aggregation().groups().isEmpty()
        && switch (ConnectorType.valueOf(plan.sourceType())) {
          case MYSQL, TIMESCALEDB, CLICKHOUSE, MONGODB, ELASTICSEARCH -> true;
          case HTTP_JSON -> false;
        };
  }

  static PreviewRequest detail(PreviewRequest request, Map<String, Object> group, ConnectorType source, List<Field> metadata) {
    var aggregation = request.aggregation();
    if (!group.keySet().equals(new HashSet<>(aggregation.groups())))
      throw new IllegalArgumentException("明细查询需要所选分组行的全部原始键");
    var filters = new ArrayList<>(request.filters());
    for (String field : aggregation.groups()) {
      Object value = group.get(field);
      TimeBucket bucket = aggregation.timeBuckets().get(field);
      if (value == null) {
        filters.add(new Filter(field, Operator.IS_NULL, null));
      } else if (source == ConnectorType.ELASTICSEARCH) {
        filters.add(searchBucket(QuerySafety.field(metadata, field), value, bucket));
      } else if (bucket == null) {
        filters.add(new Filter(field, Operator.EQ, value));
      } else {
        Instant start = timeKey(field, value);
        filters.add(new Filter(field, Operator.GTE, start.toString()));
        filters.add(new Filter(field, Operator.LT, bucketEnd(start, bucket).toString()));
      }
    }
    return new PreviewRequest(request.context(), request.fields(), filters, List.of(),
        Math.min(request.limit(), 50), null, request.filterGroup());
  }

  private static Filter searchBucket(Field field, Object value, TimeBucket bucket) {
    if (field.type() == ValueType.DATETIME) {
      Instant start = timeKey(field.name(), value);
      // An unbucketed Elasticsearch date term represents a millisecond, even for date_nanos.
      Instant end = bucket == null ? start.plusMillis(1) : bucketEnd(start, bucket);
      return new Filter(field.name(), Operator.GTE, start.toString())
          .withTimeBounds(new RelativeTime.Bounds(start, end));
    }
    // Depending on the aggregation's value source, boolean keys may be formatted as 0/1.
    if (field.type() == ValueType.BOOLEAN) {
      if ("0".equals(value.toString())) value = false;
      else if ("1".equals(value.toString())) value = true;
    }
    return new Filter(field.name(), Operator.EQ, value);
  }

  private static Instant timeKey(String field, Object value) {
    if (value instanceof String text) {
      try {
        return Instant.parse(text);
      } catch (java.time.DateTimeException invalid) {
        throw invalidTimeKey(field);
      }
    }
    throw invalidTimeKey(field);
  }

  private static IllegalArgumentException invalidTimeKey(String field) {
    return new IllegalArgumentException("分组键 " + field + " 需要有效的时间桶起点");
  }

  private static Instant bucketEnd(Instant start, TimeBucket bucket) {
    if (!bucket.unit().calendar()) {
      ChronoUnit unit = bucket.unit() == TimeBucket.Unit.MINUTE ? ChronoUnit.MINUTES : ChronoUnit.HOURS;
      if (start.equals(start.truncatedTo(unit))) return start.plus(1, unit);
    } else {
      var zone = ZoneId.of(bucket.timeZone());
      var date = start.atZone(zone).toLocalDate();
      if (start.equals(date.atStartOfDay(zone).toInstant())) {
        return switch (bucket.unit()) {
          case DAY -> date.plusDays(1).atStartOfDay(zone).toInstant();
          case WEEK -> {
            if (date.getDayOfWeek() != DayOfWeek.MONDAY) throw invalidBoundary();
            yield date.with(TemporalAdjusters.next(DayOfWeek.MONDAY)).atStartOfDay(zone).toInstant();
          }
          case MONTH -> {
            if (date.getDayOfMonth() != 1) throw invalidBoundary();
            yield date.plusMonths(1).atStartOfDay(zone).toInstant();
          }
          default -> throw invalidBoundary();
        };
      }
    }
    throw invalidBoundary();
  }

  private static IllegalArgumentException invalidBoundary() {
    return new IllegalArgumentException("分组键与当前时间粒度或时区的边界不一致");
  }
}
