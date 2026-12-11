package com.gmweb.datasource.mongo;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.mongodb.client.*;
import io.netty.channel.EventLoopGroup;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.bson.conversions.Bson;
import static com.mongodb.client.model.Filters.*;

final class MongoSession implements DataConnector.Session {
  private final ConnectionSettings settings;
  private final MongoClient client;
  private final MongoDatabase database;
  private final EventLoopGroup eventLoop;
  MongoSession(ConnectionSettings settings, MongoClient client, EventLoopGroup eventLoop) {
    this.settings = settings; this.client = client; this.database = client.getDatabase(settings.databaseName());
    this.eventLoop = eventLoop;
  }
  @Override public Probe probe() {
    long started = System.nanoTime();
    database.runCommand(new Document("ping", 1));
    objects();
    return new Probe(true, "已验证认证和集合读取目录", "MongoDB", true, (System.nanoTime() - started) / 1_000_000, "ENDPOINT");
  }
  @Override public List<DataObject> objects() {
    List<DataObject> result = new ArrayList<>();
    try (MongoCursor<String> cursor = database.listCollectionNames().maxTime(settings.timeoutSeconds(), TimeUnit.SECONDS).iterator()) {
      while (cursor.hasNext() && result.size() < 1000) result.add(new DataObject(settings.databaseName(), cursor.next(), "COLLECTION"));
    }
    return result;
  }
  @Override public List<Field> fields(String namespace, String object) {
    MongoCollection<Document> collection = collection(namespace, object);
    Map<String, ValueType> types = new LinkedHashMap<>();
    try (MongoCursor<Document> cursor = collection.find().limit(100).batchSize(10)
        .maxTime(settings.timeoutSeconds(), TimeUnit.SECONDS).iterator()) {
      while (cursor.hasNext()) MongoValues.collect(types, cursor.next(), "", 0);
    }
    return types.entrySet().stream().map(entry -> new Field(entry.getKey(), entry.getValue() == null ? ValueType.UNKNOWN : entry.getValue(), true)).toList();
  }
  @Override public ReadResult read(ReadRequest request) throws Exception {
    if (request.aggregation() != null) return CursorPreview.read(openCursor(request), request.limit());
    List<Field> metadata = fields(request.namespace(), request.object());
    QuerySafety.validate(request, metadata);
    Bson conditions = conditions(request, metadata);
    Document projection = projection(request.fields());
    Document sort = new Document();
    request.sort().forEach(item -> sort.put(item.field(), item.descending() ? -1 : 1));
    ResultCollector result = new ResultCollector(request, metadata);
    var query = collection(request.namespace(), request.object()).find(conditions)
        .projection(projection).sort(sort).limit(request.limit() + 1).batchSize(20)
        .maxTime(settings.timeoutSeconds(), TimeUnit.SECONDS);
    try (MongoCursor<Document> cursor = query.iterator()) {
      while (cursor.hasNext()) {
        Document document = cursor.next();
        Map<String, Object> row = new LinkedHashMap<>();
        request.fields().forEach(name -> row.put(name, MongoValues.path(document, name)));
        if (!result.add(row)) break;
      }
    }
    return result.result();
  }
  private MongoCollection<Document> collection(String namespace, String object) {
    if (namespace != null && !namespace.isBlank() && !settings.databaseName().equals(namespace))
      throw new IllegalArgumentException("不允许跨连接数据库读取");
    if (object == null || object.startsWith("system.") || objects().stream().noneMatch(item -> item.name().equals(object)))
      throw new IllegalArgumentException("集合不存在或账号无权读取");
    return database.getCollection(object);
  }
  @Override public QueryCursor openCursor(ReadRequest request) {
    List<Field> metadata = fields(request.namespace(), request.object());
    QuerySafety.validate(request, metadata);
    Bson conditions = conditions(request, metadata);
    if (request.aggregation() != null) return new MongoAggregateCursor(collection(request.namespace(), request.object()), request, metadata,
        conditions, settings.timeoutSeconds());
    Document projection = projection(request.fields());
    Document sort = new Document(); request.sort().forEach(item -> sort.put(item.field(), item.descending() ? -1 : 1));
    // A single native cursor traverses duplicate sort keys without restarting an offset query.
    if (!sort.containsKey("_id")) sort.put("_id", 1);
    var cursor = new MongoCursorReader(collection(request.namespace(), request.object())
        .find(conditions).projection(projection).sort(sort).batchSize(200)
        .maxTime(settings.timeoutSeconds(), TimeUnit.SECONDS).iterator());
    return new QueryCursor() {
      @Override public List<Field> fields() { return request.fields().stream().map(name -> QuerySafety.field(metadata, name)).toList(); }
      @Override public String consistency() { return "单个 MongoDB 游标；读取期间的并发写入可能影响结果，不提供时间点快照"; }
      @Override public Map<String, Object> next() {
        Document document = cursor.next();
        if (document == null) return null;
        Map<String, Object> row = new LinkedHashMap<>();
        request.fields().forEach(name -> row.put(name, MongoValues.path(document, name))); return row;
      }
      @Override public void close() { cursor.close(); }
    };
  }

  private Bson conditions(ReadRequest request, List<Field> metadata) {
    List<Bson> conditions = new ArrayList<>();
    request.filters().forEach(item -> conditions.add(filter(item, QuerySafety.field(metadata, item.field()))));
    if (request.filterGroup() != null) conditions.add(group(request.filterGroup(), metadata));
    return conditions.isEmpty() ? new Document() : and(conditions);
  }

  private Bson group(ConditionGroup group, List<Field> metadata) {
    if (group.logic().nested()) throw new IllegalArgumentException("同元素条件组需要 Elasticsearch 嵌套字段");
    List<Bson> conditions = new ArrayList<>();
    group.filters().forEach(item -> conditions.add(filter(item, QuerySafety.field(metadata, item.field()))));
    group.groups().forEach(child -> conditions.add(group(child, metadata)));
    return group.logic() == ConditionGroup.Logic.AND ? and(conditions) : or(conditions);
  }

  static Document projection(List<String> fields) {
    Set<String> selected = Set.copyOf(fields);
    Document projection = new Document();
    for (String field : fields) {
      if (!hasSelectedAncestor(field, selected)) projection.put(field, 1);
    }
    if (projection.keySet().stream().noneMatch(name -> name.equals("_id") || name.startsWith("_id.")))
      projection.put("_id", 0);
    return projection;
  }

  private static boolean hasSelectedAncestor(String field, Set<String> selected) {
    for (int dot = field.indexOf('.'); dot >= 0; dot = field.indexOf('.', dot + 1)) {
      if (selected.contains(field.substring(0, dot))) return true;
    }
    return false;
  }

  private Bson filter(Filter filter, Field field) {
    String key = filter.field();
    if (filter.operator() == Operator.IS_NULL) return and(exists(key, true), eq(key, null));
    if (filter.operator() == Operator.NOT_NULL) return and(exists(key, true), ne(key, null));
    if (filter.usesRelativeTime()) {
      var bounds = filter.requireTimeBounds();
      return and(gte(key, Date.from(bounds.startInclusive())), lt(key, Date.from(bounds.endExclusive())));
    }
    if (filter.operator() == Operator.IN)
      return in(key, ((List<?>) filter.value()).stream().map(value -> MongoValues.input(field, value)).toList());
    Object value = MongoValues.input(field, filter.value());
    return switch (filter.operator()) {
      case EQ -> eq(key, value); case NE -> and(exists(key, true), ne(key, value));
      case GT -> gt(key, value); case GTE -> gte(key, value); case LT -> lt(key, value); case LTE -> lte(key, value);
      default -> throw new IllegalArgumentException("Unsupported operator");
    };
  }
  @Override public void close() {
    try { client.close(); } finally { eventLoop.shutdownGracefully(); }
  }
}
