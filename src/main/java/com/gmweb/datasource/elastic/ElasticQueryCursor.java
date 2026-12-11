package com.gmweb.datasource.elastic;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import java.util.*;

/** A PIT is renewed on each page and closed on exhaustion, explicit cancellation or expiry. */
final class ElasticQueryCursor implements QueryCursor {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final ElasticsearchClient client;
  private final ElasticPageRequest search;
  private final ReadRequest request;
  private final List<Field> fields;
  private final Map<String, Object> body;
  private String pit;
  private Iterator<Map<String, Object>> rows = Collections.emptyIterator();
  private List<Object> after;
  private boolean exhausted;

  ElasticQueryCursor(ElasticsearchClient client, ReadRequest request, List<Field> fields, Map<String, Object> query, int timeout) throws Exception {
    this.client = client; this.request = request; this.fields = fields;
    this.search = new ElasticPageRequest(client);
    body = new LinkedHashMap<>(query); body.put("size", 200); body.put("timeout", timeout + "s");
    List<Object> sort = new ArrayList<>();
    request.sort().forEach(item -> sort.add(Map.of(item.field(), item.descending() ? "desc" : "asc")));
    sort.add(Map.of("_shard_doc", "asc")); body.put("sort", sort);
    pit = client.openPointInTime(builder -> builder.index(request.object()).keepAlive(time -> time.time("2m"))).id();
  }
  @Override public List<Field> fields() { return fields; }
  @Override public String consistency() { return "Elasticsearch PIT 时间点视图与 search_after；会话关闭或超时后释放"; }
  @Override public synchronized Map<String, Object> next() throws Exception {
    if (!rows.hasNext() && !exhausted) fetch();
    return rows.hasNext() ? rows.next() : null;
  }
  private void fetch() throws Exception {
    body.put("pit", Map.of("id", pit, "keep_alive", "2m"));
    if (after != null) body.put("search_after", after);
    String payload = JSON.writeValueAsString(body);
    var response = search.read(payload);
    if (response.pitId() != null) pit = response.pitId();
    ElasticsearchSession.requireComplete(response);
    List<Map<String, Object>> page = new ArrayList<>();
    for (var hit : response.hits().hits()) {
      if (hit.source() == null) throw new IllegalArgumentException("索引未启用 _source，不能完整读取结果");
      Map<?, ?> source = hit.source().to(Map.class); Map<String, Object> row = new LinkedHashMap<>();
      request.fields().forEach(name -> row.put(name, ElasticsearchSession.path(source, name))); page.add(row);
      after = hit.sort().stream().map(value -> JSON.convertValue(value._get(), Object.class)).toList();
    }
    rows = page.iterator(); exhausted = page.size() < 200;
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
