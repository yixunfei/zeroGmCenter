package com.gmweb.datasource.http;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.RemoteConnection;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.service.SecretProvider;
import java.time.Duration;
import java.util.*;

final class HttpDataSession implements DataConnector.Session {
  private final ConnectionSettings settings;
  private final long tenant;
  private final RemoteConnectionRepository remotes;
  private final RemoteHttpClient http;
  private final SecretProvider secrets;
  HttpDataSession(ConnectionSettings settings, long tenant, RemoteConnectionRepository remotes, RemoteHttpClient http, SecretProvider secrets) {
    this.settings = settings; this.tenant = tenant; this.remotes = remotes; this.http = http; this.secrets = secrets;
  }
  @Override public Probe probe() {
    connection();
    return new Probe(true, "API 连接配置有效；请通过具体资源预览验证实际读取", "HTTP API", false, 0, "CONFIGURATION_ONLY");
  }
  @Override public List<DataObject> objects() { return List.of(); }
  @Override public List<Field> fields(String namespace, String object) {
    return HttpResponses.describe(rows(namespace, object));
  }
  @Override public ReadResult read(ReadRequest request) {
    if (request.aggregation() != null) throw new IllegalArgumentException("API 尚未配置全量聚合能力");
    if (request.hasFilters() || !request.sort().isEmpty())
      throw new IllegalArgumentException("此 API 尚未配置服务端筛选/排序能力，不能忽略这些条件执行");
    List<Map<String, Object>> rows = rows(request.namespace(), request.object());
    List<Field> metadata = HttpResponses.describe(rows);
    QuerySafety.validate(request, metadata);
    ResultCollector collector = new ResultCollector(request, metadata);
    for (Map<String, Object> source : rows) {
      Map<String, Object> result = new LinkedHashMap<>();
      request.fields().forEach(name -> result.put(name, source.get(name)));
      if (!collector.add(result)) break;
    }
    ReadResult result = collector.result();
    return new ReadResult(result.fields(), result.rows(), result.truncated(), "API_RESPONSE_ONLY", result.elapsedMs());
  }
  /**
   * Opens the registered pagination cursor — page/pageSize, offset/limit or cursor token, never
   * more than one. The pagination contract must be registered on the binding and carried by the
   * physical request; without it this source stays limited to single-response previews, and a
   * request carrying more than one contract is rejected fail-closed as a defensive double check
   * of the registration layer. The execution-layer guard is re-run before every page fetch so
   * authorization, configuration version, mapping and field policy are re-checked per request; a
   * guard failure aborts the cursor incompletely. The connector itself performs no authorization.
   */
  @Override public QueryCursor openCursor(ReadRequest request, Runnable guard) {
    int registered = countProtocol(request.httpPagination(), request.httpOffsetPagination(), request.httpCursorPagination());
    if (registered > 1)
      throw new IllegalArgumentException("绑定同时登记了多种分页协议，不能执行连续读取或全量导出");
    if (registered == 0)
      throw new IllegalArgumentException("此 API 未登记完整分页协议，不能执行连续读取或全量导出");
    if (request.aggregation() != null) throw new IllegalArgumentException("API 尚未配置全量聚合能力");
    if (request.hasFilters() || !request.sort().isEmpty())
      throw new IllegalArgumentException("此 API 尚未配置服务端筛选/排序能力，不能忽略这些条件执行");
    String path = HttpResponses.validatedPath(request.object());
    RemoteConnection connection = connection();
    // The registered protocol dot paths locate fields from the response root; the binding
    // namespace only serves single-response previews and does not participate in pagination.
    String urlPrefix = urlPrefix(path, connection);
    Map<String, String> headers = authorizedHeaders(connection);
    Duration timeout = Duration.ofSeconds(settings.timeoutSeconds());
    if (request.httpOffsetPagination() != null)
      return new HttpOffsetCursor(http, urlPrefix, headers, "", request.httpOffsetPagination(), timeout, guard);
    if (request.httpCursorPagination() != null)
      return new HttpCursorPaginationCursor(http, urlPrefix, headers, "", request.httpCursorPagination(), timeout, guard);
    return new HttpPaginationCursor(http, urlPrefix, headers, "", request.httpPagination(), timeout, guard);
  }

  private static int countProtocol(Object... protocols) {
    int present = 0;
    for (Object protocol : protocols) if (protocol != null) present++;
    return present;
  }
  private RemoteConnection connection() {
    return remotes.findByTenantIdAndId(tenant, settings.remoteConnectionId()).filter(RemoteConnection::isEnabled)
        .orElseThrow(() -> new IllegalArgumentException("API 连接已禁用或不存在"));
  }
  private String urlPrefix(String path, RemoteConnection connection) {
    return connection.getBaseUrl().replaceAll("/$", "") + path;
  }
  private List<Map<String, Object>> rows(String namespace, String path) {
    RemoteConnection connection = connection();
    Object value = http.requestControlled("GET", urlPrefix(HttpResponses.validatedPath(path), connection),
        authorizedHeaders(connection), null, Object.class)
        .block(Duration.ofSeconds(settings.timeoutSeconds()));
    value = HttpResponses.applyNamespace(value, namespace);
    if (!(value instanceof List<?> list)) throw new IllegalArgumentException("响应结果不是数组，请填写正确的结果路径，如 data.rows");
    if (list.size() > 1000) throw new IllegalArgumentException("API 单次响应超过 1000 行，请先配置有界业务端点");
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Object item : list) {
      if (!(item instanceof Map<?, ?> map)) throw new IllegalArgumentException("API 数组必须由数据对象组成");
      Map<String, Object> row = new LinkedHashMap<>();
      map.forEach((key, field) -> row.put(String.valueOf(key), field));
      rows.add(row);
    }
    return rows;
  }
  private Map<String, String> authorizedHeaders(RemoteConnection connection) {
    Map<String, String> headers = new HashMap<>();
    String secret = connection.getSecretReferenceId() == null ? null : secrets.resolve(tenant, connection.getSecretReferenceId());
    if ("BEARER".equals(connection.getAuthType())) headers.put("Authorization", "Bearer " + requiredSecret(secret));
    else if ("API_KEY".equals(connection.getAuthType())) headers.put(connection.getAuthHeader(), requiredSecret(secret));
    else if (!"NONE".equals(connection.getAuthType())) throw new IllegalArgumentException("当前 API 认证方式不受支持");
    return headers;
  }
  private String requiredSecret(String value) {
    if (value == null || value.isBlank() || value.contains("\r") || value.contains("\n")) throw new IllegalArgumentException("API 凭据不可用");
    return value;
  }
  @Override public void close() {}
}
