package com.gmweb.datasource.elastic;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import java.util.*;

/** Composite buckets are paginated rather than returning a silently truncated terms top-N. */
final class ElasticAggregateCursor implements QueryCursor {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final ElasticsearchClient client;
  private final ElasticPageRequest search;
  private final Aggregation aggregation;
  private final List<Field> fields;
  private final Map<String, Object> body;
  private final Map<String, Object> metrics = new LinkedHashMap<>();
  private final Map<String, Object> composite = new LinkedHashMap<>();
  private String pit;
  private boolean exhausted;
  private Iterator<Map<String, Object>> rows = Collections.emptyIterator();

  ElasticAggregateCursor(ElasticsearchClient client, ReadRequest request, List<Field> metadata, Map<String, Object> query, int timeout) throws Exception {
    this.client = client; aggregation = request.aggregation(); aggregation.validate(metadata, ConnectorType.ELASTICSEARCH); fields = aggregation.columns(metadata);
    this.search = new ElasticPageRequest(client);
    body = new LinkedHashMap<>(query); body.remove("_source"); body.put("size", 0); body.put("timeout", timeout + "s");
    body.put("track_total_hits", true);
    for (int i = 0; i < aggregation.metrics().size(); i++) {
      var metric = aggregation.metrics().get(i);
      if (metric.operation() == Aggregation.Operation.COUNT_NON_NULL)
        metrics.put(Aggregation.alias(i), Map.of("filter", Map.of("exists", Map.of("field", metric.field()))));
      else if (metric.operation() != Aggregation.Operation.COUNT_ROWS)
        metrics.put(Aggregation.alias(i), Map.of(metric.operation().name().toLowerCase(Locale.ROOT), Map.of("field", metric.field())));
      if (Set.of(Aggregation.Operation.AVG, Aggregation.Operation.MIN, Aggregation.Operation.MAX).contains(metric.operation()))
        metrics.put("__gm_count_" + i, Map.of("value_count", Map.of("field", metric.field())));
    }
    List<Object> sources = new ArrayList<>();
    for (int i = 0; i < aggregation.groups().size(); i++) sources.add(Map.of("g" + i, groupSource(aggregation.groups().get(i))));
    composite.put("sources", sources); composite.put("size", 200);
    pit = client.openPointInTime(builder -> builder.index(request.object()).keepAlive(time -> time.time("2m"))).id();
  }

  private Map<String, Object> groupSource(String field) {
    TimeBucket bucket = aggregation.timeBuckets().get(field);
    if (bucket == null) return Map.of("terms", Map.of("field", field, "missing_bucket", true));
    String interval = switch (bucket.unit()) {
      case MINUTE -> "1m";
      case HOUR -> "1h";
      case DAY -> "1d";
      case WEEK -> "1w";
      case MONTH -> "1M";
    };
    return Map.of("date_histogram", Map.of("field", field, "missing_bucket", true,
        bucket.unit().calendar() ? "calendar_interval" : "fixed_interval", interval, "time_zone", bucket.timeZone()));
  }
  @Override public List<Field> fields() { return fields; }
  @Override public String consistency() { return "Elasticsearch PIT 原生聚合；数值为双精度浮点，分组包含缺失值；多值字段采用数据库原生语义"; }
  @Override public synchronized Map<String, Object> next() throws Exception {
    if (!rows.hasNext() && !exhausted) fetch();
    return rows.hasNext() ? rows.next() : null;
  }
  private void fetch() throws Exception {
    body.put("pit", Map.of("id", pit, "keep_alive", "2m"));
    body.put("aggs", aggregation.groups().isEmpty() ? metrics : Map.of("groups", Map.of("composite", composite, "aggs", metrics)));
    String payload = JSON.writeValueAsString(body);
    var response = search.read(payload);
    if (response.pitId() != null) pit = response.pitId();
    ElasticsearchSession.requireComplete(response);
    List<Map<String, Object>> page = new ArrayList<>();
    if (aggregation.groups().isEmpty()) {
      page.add(metrics(response.aggregations(), response.hits().total().value())); exhausted = true;
    } else {
      var buckets = response.aggregations().get("groups").composite();
      for (var bucket : buckets.buckets().array()) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < aggregation.groups().size(); i++) {
          Object key = bucket.key().get("g" + i)._get();
          if (fields.get(i).type() == ValueType.DATETIME && key instanceof Number timestamp) key = java.time.Instant.ofEpochMilli(timestamp.longValue()).toString();
          row.put(aggregation.groups().get(i), ResultCollector.normalize(key));
        }
        row.putAll(metrics(bucket.aggregations(), bucket.docCount())); page.add(row);
      }
      Map<String, Object> after = new LinkedHashMap<>(); buckets.afterKey().forEach((key, value) -> after.put(key, value._get()));
      composite.put("after", after); exhausted = page.isEmpty() || after.isEmpty();
    }
    rows = page.iterator();
  }
  private Map<String, Object> metrics(Map<String, co.elastic.clients.elasticsearch._types.aggregations.Aggregate> values, long count) {
    Map<String, Object> row = new LinkedHashMap<>();
    for (int i = 0; i < aggregation.metrics().size(); i++) {
      String key = Aggregation.alias(i); var metric = aggregation.metrics().get(i); var value = values.get(key);
      Object number = switch (metric.operation()) {
        case COUNT_ROWS -> count; case COUNT_NON_NULL -> value.filter().docCount();
        case SUM -> value.sum().value(); case AVG -> value.avg().value();
        case MIN -> value.min().value(); case MAX -> value.max().value();
        default -> throw new IllegalArgumentException("Unsupported aggregate");
      };
      if (number instanceof Double decimal && !Double.isFinite(decimal)) number = null;
      if (values.containsKey("__gm_count_" + i) && values.get("__gm_count_" + i).valueCount().value() == 0) number = null;
      row.put(key, ResultCollector.normalize(number));
    }
    return row;
  }
  @Override public void close() throws Exception {
    search.cancel();
    String id;
    synchronized (this) {
      exhausted = true;
      rows = Collections.emptyIterator();
      id = pit;
      pit = null;
    }
    if (id != null) client.closePointInTime(builder -> builder.id(id));
  }
}
