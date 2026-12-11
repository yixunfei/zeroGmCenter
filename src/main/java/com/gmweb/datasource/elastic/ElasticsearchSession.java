package com.gmweb.datasource.elastic;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.indices.GetMappingResponse;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import java.io.StringReader;
import java.util.*;

final class ElasticsearchSession implements DataConnector.PreparedPreviewSession {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final ConnectionSettings settings;
  private final ElasticsearchClient client;
  private final RestClientTransport transport;
  ElasticsearchSession(ConnectionSettings settings, ElasticsearchClient client, RestClientTransport transport) {
    this.settings = settings; this.client = client; this.transport = transport;
  }
  @Override public Probe probe() throws Exception {
    long started = System.nanoTime();
    objects();
    return new Probe(true, "已验证认证和索引映射读取权限", "Elasticsearch", true, (System.nanoTime() - started) / 1_000_000, "ENDPOINT");
  }
  @Override public List<DataObject> objects() throws Exception {
    var mappings = readMapping(settings.databaseName());
    if (mappings.result().isEmpty()) return List.of();
    String name = settings.databaseName();
    return List.of(new DataObject("", name, "INDEX"));
  }
  @Override public List<Field> fields(String namespace, String object) throws Exception {
    return mapping(object).fields();
  }
  private ElasticFieldMapping mapping(String object) throws Exception {
    return new ElasticFieldMapping(authorizedMapping(object));
  }
  private GetMappingResponse authorizedMapping(String object) throws Exception {
    requireObject(object);
    return readMapping(object);
  }
  private GetMappingResponse readMapping(String object) throws Exception {
    return client.indices().getMapping(request -> request.index(object));
  }
  static void requireComplete(SearchResponse<?> response) {
    if (response.timedOut()) throw new SourceReadFailure(SourceReadFailure.Reason.TIMEOUT);
    if (response.shards().failed().longValue() > 0) throw new SourceReadFailure(SourceReadFailure.Reason.PARTIAL);
  }
  @Override public ReadResult read(ReadRequest request) throws Exception {
    if (request.aggregation() != null) return CursorPreview.read(openCursor(request), request.limit());
    return readRows(request, mapping(request.object()));
  }
  @Override public DataConnector.PreparedPreview preparePreview(ReadRequest request) throws Exception {
    String object = request.object();
    GetMappingResponse response = authorizedMapping(object);
    ElasticFieldMapping mapping = new ElasticFieldMapping(response);
    // Aliases and backing-index references must check their current membership and mapping at dispatch.
    boolean concrete = request.aggregation() == null && Objects.equals(settings.databaseName(), object)
        && response.result().keySet().equals(Set.of(object));
    return new DataConnector.PreparedPreview(mapping.fields(),
        concrete ? resolved -> readRows(resolved, mapping) : this::read);
  }
  private ReadResult readRows(ReadRequest request, ElasticFieldMapping mapping) throws Exception {
    List<Field> metadata = mapping.fields();
    QuerySafety.validate(request, metadata);
    Map<String, Object> body = body(request, metadata, mapping);
    body.put("size", request.limit() + 1);
    body.put("timeout", settings.timeoutSeconds() + "s");
    if (!request.sort().isEmpty()) body.put("sort", request.sort().stream()
        .map(sort -> Map.of(sort.field(), sort.descending() ? "desc" : "asc")).toList());
    String json = JSON.writeValueAsString(body);
    var response = client.search(builder -> builder.index(request.object()).withJson(new StringReader(json)), JsonData.class);
    requireComplete(response);
    ResultCollector result = new ResultCollector(request, metadata);
    for (var hit : response.hits().hits()) {
      if (hit.source() == null) continue;
      Map<?, ?> source = hit.source().to(Map.class);
      Map<String, Object> row = new LinkedHashMap<>();
      request.fields().forEach(name -> row.put(name, path(source, name)));
      if (!result.add(row)) break;
    }
    return result.result();
  }
  @Override public QueryCursor openCursor(ReadRequest request) throws Exception {
    ElasticFieldMapping mapping = mapping(request.object());
    List<Field> metadata = mapping.fields();
    QuerySafety.validate(request, metadata);
    Map<String, Object> body = body(request, metadata, mapping);
    if (request.aggregation() != null) return new ElasticAggregateCursor(client, request, metadata, body, settings.timeoutSeconds());
    return new ElasticQueryCursor(client, request, request.fields().stream().map(name -> QuerySafety.field(metadata, name)).toList(), body, settings.timeoutSeconds());
  }
  private Map<String, Object> body(ReadRequest request, List<Field> metadata, ElasticFieldMapping mapping) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("_source", Map.of("includes", request.fields()));
    body.put("track_total_hits", false);
    body.put("query", ElasticFilterQuery.compile(request.filters(), request.filterGroup(), metadata, mapping));
    return body;
  }
  private void requireObject(String object) throws Exception {
    // Existing bindings may name a backing index from the former discovery response.
    if (!Objects.equals(settings.databaseName(), object) && (object == null
        || !readMapping(settings.databaseName()).result().containsKey(object)))
      throw new IllegalArgumentException("索引不在已授权连接的范围内");
  }
  static Object path(Map<?, ?> source, String name) {
    Object value = source;
    for (String segment : name.split("\\.")) value = value instanceof Map<?, ?> map ? map.get(segment) : null;
    return ResultCollector.normalize(value);
  }
  @Override public void close() throws Exception { transport.close(); }
}
