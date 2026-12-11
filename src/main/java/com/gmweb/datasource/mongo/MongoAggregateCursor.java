package com.gmweb.datasource.mongo;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.mongodb.client.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.bson.conversions.Bson;

final class MongoAggregateCursor implements QueryCursor {
  private final MongoCursorReader cursor;
  private final Aggregation aggregation;
  private final List<Field> fields;
  private boolean emitted;

  MongoAggregateCursor(MongoCollection<Document> collection, ReadRequest request, List<Field> metadata, Bson filter, int timeout) {
    aggregation = request.aggregation(); aggregation.validate(metadata, ConnectorType.MONGODB); fields = aggregation.columns(metadata);
    List<Bson> pipeline = new ArrayList<>(); pipeline.add(new Document("$match", filter));
    Document key = new Document();
    for (int i = 0; i < aggregation.groups().size(); i++) key.put("g" + i, group(aggregation.groups().get(i)));
    Document group = new Document("_id", key.isEmpty() ? null : key);
    for (int i = 0; i < aggregation.metrics().size(); i++) {
      var metric = aggregation.metrics().get(i);
      group.put(Aggregation.alias(i), metricExpression(metric));
    }
    pipeline.add(new Document("$group", group));
    Document projection = new Document("_id", 0);
    for (int i = 0; i < aggregation.groups().size(); i++) projection.put("g" + i, "$_id.g" + i);
    for (int i = 0; i < aggregation.metrics().size(); i++) {
      String alias = Aggregation.alias(i);
      projection.put(alias, aggregation.metrics().get(i).operation() == Aggregation.Operation.COUNT_DISTINCT
          ? new Document("$size", new Document("$setDifference", List.of("$" + alias, Collections.singletonList(null)))) : 1);
    }
    pipeline.add(new Document("$project", projection));
    Document sort = new Document(); for (int i = 0; i < aggregation.groups().size(); i++) sort.put("g" + i, 1);
    if (!sort.isEmpty()) pipeline.add(new Document("$sort", sort));
    cursor = new MongoCursorReader(collection.aggregate(pipeline).allowDiskUse(false).batchSize(200)
        .maxTime(timeout, TimeUnit.SECONDS).iterator());
  }

  private static Document metricExpression(Aggregation.Metric metric) {
    String field = "$" + metric.field();
    return switch (metric.operation()) {
      case COUNT_ROWS -> new Document("$sum", 1);
      case COUNT_NON_NULL -> {
        Document present = new Document("$ne", Arrays.asList(new Document("$ifNull", Arrays.asList(field, null)), null));
        yield new Document("$sum", new Document("$cond", List.of(present, 1, 0)));
      }
      case COUNT_DISTINCT -> new Document("$addToSet", field);
      default -> new Document("$" + metric.operation().name().toLowerCase(Locale.ROOT), field);
    };
  }

  private Document group(String field) {
    TimeBucket bucket = aggregation.timeBuckets().get(field);
    if (bucket == null) return new Document("$ifNull", Arrays.asList("$" + field, null));
    var settings = new Document("date", "$" + field)
        .append("unit", bucket.unit().name().toLowerCase(Locale.ROOT)).append("timezone", bucket.timeZone());
    if (bucket.unit() == TimeBucket.Unit.WEEK) settings.append("startOfWeek", "monday");
    return new Document("$dateTrunc", settings);
  }
  @Override public List<Field> fields() { return fields; }
  @Override public String consistency() { return "MongoDB 原生聚合；空值与缺失值合并分组；精确去重受服务器聚合内存限制"; }
  @Override public Map<String, Object> next() {
    Document result = cursor.next();
    if (result == null) {
      if (emitted || !aggregation.groups().isEmpty()) return null;
      emitted = true; Map<String, Object> row = new LinkedHashMap<>();
      for (int i = 0; i < aggregation.metrics().size(); i++) row.put(Aggregation.alias(i), switch (aggregation.metrics().get(i).operation()) {
        case COUNT_ROWS, COUNT_NON_NULL, COUNT_DISTINCT, SUM -> 0L; default -> null;
      });
      return row;
    }
    emitted = true;
    Map<String, Object> row = new LinkedHashMap<>();
    for (int i = 0; i < aggregation.groups().size(); i++) row.put(aggregation.groups().get(i), MongoValues.output(result.get("g" + i)));
    for (int i = 0; i < aggregation.metrics().size(); i++) row.put(Aggregation.alias(i), MongoValues.output(result.get(Aggregation.alias(i))));
    return row;
  }
  @Override public void close() { cursor.close(); }
}
