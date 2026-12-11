package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.DataSource;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Executes tenant-scoped HTTP sources and pooled, read-only JDBC sources. */
@Service
public class DataSourceExecutionService {
  private final DataSourceRepository sources;
  private final com.gmweb.repo.RemoteConnectionRepository connections;
  private final com.gmweb.remote.RemoteHttpClient http;
  private final ObjectMapper mapper;
  private final SecretProvider secrets;
  private final JdbcUrlPolicy jdbcPolicy;
  private final AuditService auditService;
  private final DataSourcePoolManager pools;
  private final ReadOnlyJdbcExecutor jdbcExecutor;
  private final int maxTimeoutSeconds;
  private final int maxRows;
  private final int maxBytes;

  public DataSourceExecutionService(
      DataSourceRepository sources,
      com.gmweb.repo.RemoteConnectionRepository connections,
      com.gmweb.remote.RemoteHttpClient http,
      ObjectMapper mapper,
      SecretProvider secrets,
      JdbcUrlPolicy jdbcPolicy,
      AuditService auditService,
      DataSourcePoolManager pools,
      ReadOnlyJdbcExecutor jdbcExecutor,
      @Value("${app.sql-readonly.query-timeout-seconds:30}") int maxTimeoutSeconds,
      @Value("${app.sql-readonly.max-rows:1000}") int maxRows,
      @Value("${app.sql-readonly.max-bytes:1000000}") int maxBytes) {
    this.sources = sources;
    this.connections = connections;
    this.http = http;
    this.mapper = mapper;
    this.secrets = secrets;
    this.jdbcPolicy = jdbcPolicy;
    this.auditService = auditService;
    this.pools = pools;
    this.jdbcExecutor = jdbcExecutor;
    this.maxTimeoutSeconds = Math.max(1, Math.min(maxTimeoutSeconds, 300));
    this.maxRows = Math.max(1, Math.min(maxRows, 10000));
    this.maxBytes = Math.max(1024, Math.min(maxBytes, 10000000));
  }

  public Mono<Object> execute(Long id, Map<String, Object> parameters) {
    long tenantId = TenantContext.require();
    DataSource source = requireLegacySource(tenantId, id);
    if (!source.isEnabled()) throw new IllegalArgumentException("Data source is disabled");
    Map<String, Object> input = parameters == null ? Map.of() : Map.copyOf(parameters);
    if ("SQL_READONLY".equalsIgnoreCase(source.getSourceType())) {
      JdbcRuntime runtime = jdbcRuntime(tenantId, source);
      return Mono.fromCallable(() -> jdbcExecutor.query(runtime.type(), runtime.dataSource(), runtime.config(), input,
              runtime.timeoutSeconds(), runtime.maxRows(), runtime.maxBytes()))
          .subscribeOn(Schedulers.boundedElastic()).cast(Object.class);
    }
    if (!"HTTP_JSON".equalsIgnoreCase(source.getSourceType())) throw new IllegalArgumentException("Unsupported data source type");
    return executeHttp(source, input);
  }

  public Map<String, Object> testConnection(Long id, String operator) {
    long tenantId = TenantContext.require();
    DataSource source = requireLegacySource(tenantId, id);
    if (!source.isEnabled()) throw new IllegalArgumentException("Data source is disabled");
    long started = System.currentTimeMillis();
    try {
      Map<String, Object> result = probeConnection(source, null);
      markHealth(source, true, null);
      audit(operator, true, System.currentTimeMillis() - started, source);
      result.put("success", true);
      result.put("latencyMs", System.currentTimeMillis() - started);
      return result;
    } catch (Exception e) {
      String safe = classify(e);
      markHealth(source, false, safe);
      audit(operator, false, System.currentTimeMillis() - started, source);
      return new LinkedHashMap<>(Map.of("success", false, "databaseType", databaseType(source),
          "latencyMs", System.currentTimeMillis() - started, "error", safe));
    }
  }

  boolean probeServerBinding(long id) {
    long tenantId = TenantContext.require();
    DataSource source = requireLegacySource(tenantId, id);
    ConnectionVersion version = connectionVersion(source);
    boolean ready;
    try {
      probeConnection(source, Duration.ofSeconds(5));
      ready = true;
    } catch (Exception failure) {
      ready = false;
    }
    try {
      if (version.equals(connectionVersion(requireLegacySource(tenantId, id)))) return ready;
    } catch (IllegalArgumentException removed) {
      // The proposed connection changed or was disabled while its probe was running.
    }
    throw new OperationConflictException("拟绑定数据源已变更，请重新测试");
  }

  private Map<String, Object> probeConnection(DataSource source, Duration httpTimeout) throws Exception {
    if ("SQL_READONLY".equalsIgnoreCase(source.getSourceType())) {
      JdbcRuntime runtime = jdbcRuntime(source.getTenantId(), source);
      return jdbcExecutor.test(runtime.type(), runtime.dataSource());
    }
    if (!"HTTP_JSON".equalsIgnoreCase(source.getSourceType()))
      throw new IllegalArgumentException("Unsupported data source type");
    Mono<Object> request = executeHttp(source, Map.of());
    if (httpTimeout == null) request.block();
    else request.block(httpTimeout);
    return new LinkedHashMap<>(Map.of("sourceType", "HTTP_JSON", "databaseType", "HTTP"));
  }

  private ConnectionVersion connectionVersion(DataSource source) {
    if (!source.isEnabled()) throw new IllegalArgumentException("拟绑定数据源已停用");
    Long remote = source.getConnectionId() == null ? null
        : connections.findByTenantIdAndId(source.getTenantId(), source.getConnectionId()).filter(com.gmweb.model.RemoteConnection::isEnabled)
            .orElseThrow(() -> new IllegalArgumentException("拟绑定数据源的远程连接不可用")).getVersion();
    Long secret = source.getPasswordSecretReferenceId() == null ? null
        : secrets.configured(source.getTenantId(), source.getPasswordSecretReferenceId()).getVersion();
    return new ConnectionVersion(source.getConfigVersion(), remote, secret);
  }

  private record ConnectionVersion(long source, Long remote, Long secret) {}

  public Map<String, Object> health(Long id) {
    DataSource source = requireLegacySource(TenantContext.require(), id);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("id", source.getId());
    result.put("enabled", source.isEnabled());
    result.put("sourceType", source.getSourceType());
    result.put("databaseType", databaseType(source));
    result.put("lastTestedAt", source.getLastTestedAt());
    result.put("lastTestSuccess", source.getLastTestSuccess());
    result.put("lastTestError", source.getLastTestError());
    return result;
  }

  private JdbcRuntime jdbcRuntime(long tenantId, DataSource source) {
    String type = databaseType(source);
    String url = source.getDatabaseUrl();
    if (url == null || url.isBlank()) throw new IllegalArgumentException("databaseUrl is required");
    jdbcPolicy.validate(type, url);
    if (source.getConfigJson() == null || source.getConfigJson().isBlank()) throw new IllegalArgumentException("configJson is required");
    JsonNode config;
    try { config = mapper.readTree(source.getConfigJson()); }
    catch (Exception e) { throw new IllegalArgumentException("Data source configJson must be valid JSON"); }
    if (config.has("password") || config.has("passwordSecretReferenceId") || config.has("jdbcUrl") || config.has("username")) {
      throw new IllegalArgumentException("Database connection credentials must use structured fields");
    }
    String password = source.getPasswordSecretReferenceId() == null ? "" : secrets.resolve(source.getPasswordSecretReferenceId());
    javax.sql.DataSource pool = pools.get(new DataSourcePoolManager.DataSourceConfig(tenantId, source.getId(), type, url,
        Objects.toString(source.getDatabaseUsername(), ""), password, DataSourcePoolManager.DataSourceConfig.fingerprint(source)));
    int timeout = bounded(config, "queryTimeoutSeconds", maxTimeoutSeconds);
    int rows = bounded(config, "maxRows", maxRows);
    int bytes = bounded(config, "maxBytes", maxBytes);
    return new JdbcRuntime(type, pool, config, timeout, rows, bytes);
  }

  private Mono<Object> executeHttp(DataSource source, Map<String, Object> parameters) {
    var connection = source.getConnectionId() == null ? null
        : connections.findByTenantIdAndId(TenantContext.require(), source.getConnectionId()).orElse(null);
    if (connection == null || !connection.isEnabled()) throw new IllegalArgumentException("Data source connection is unavailable");
    JsonNode config;
    try { config = mapper.readTree(source.getConfigJson()); }
    catch (Exception e) { throw new IllegalArgumentException("Data source configJson must be valid JSON"); }
    String path = text(config, "path");
    if (!path.startsWith("/") || path.contains("..") || path.contains("\\") || path.matches(".*[\\r\\n].*")) throw new IllegalArgumentException("Data source path is invalid");
    String url = connection.getBaseUrl().replaceAll("/$", "") + path;
    Map<String, String> headers = new LinkedHashMap<>();
    JsonNode headerNode = config.get("headers");
    if (headerNode != null && headerNode.isObject()) headerNode.fields().forEachRemaining(entry -> {
      if (!entry.getKey().matches("[A-Za-z][A-Za-z0-9-]{0,99}") || entry.getKey().equalsIgnoreCase("Authorization") || entry.getKey().equalsIgnoreCase("Cookie") || entry.getValue().isContainerNode()) throw new IllegalArgumentException("Data source header is not allowed");
      headers.put(entry.getKey(), entry.getValue().asText());
    });
    parameters.forEach((key, value) -> { if (!key.matches("[A-Za-z_][A-Za-z0-9_.-]{0,99}") || value == null) throw new IllegalArgumentException("Data source parameter is invalid"); });
    String query = parameters.entrySet().stream().map(entry -> java.net.URLEncoder.encode(entry.getKey(), java.nio.charset.StandardCharsets.UTF_8) + "=" + java.net.URLEncoder.encode(String.valueOf(entry.getValue()), java.nio.charset.StandardCharsets.UTF_8)).reduce((left, right) -> left + "&" + right).orElse("");
    if (!query.isBlank()) url += "?" + query;
    return http.requestControlled("GET", url, headers, null, Object.class).cast(Object.class);
  }

  private DataSource requireSource(long tenantId, Long id) { return sources.findByTenantIdAndId(tenantId, id).orElseThrow(() -> new IllegalArgumentException("Data source not found")); }
  private DataSource requireLegacySource(long tenantId, Long id) {
    DataSource source = requireSource(tenantId, id);
    if ("MANAGED".equalsIgnoreCase(Objects.toString(source.getSourceType(), "")))
      throw new IllegalArgumentException("托管连接请使用数据平台查询工作台");
    return source;
  }
  private String databaseType(DataSource source) { return jdbcPolicy.normalizeType(source.getDatabaseType() == null ? "MYSQL" : source.getDatabaseType()); }
  private int bounded(JsonNode config, String key, int max) { int value = config.has(key) ? config.get(key).asInt() : max; if (value < 1 || value > max) throw new IllegalArgumentException(key + " is out of range"); return value; }
  private String text(JsonNode node, String field) { JsonNode value = node.get(field); if (value == null || !value.isTextual() || value.asText().isBlank()) throw new IllegalArgumentException("Data source config requires " + field); return value.asText(); }
  private void markHealth(DataSource source, boolean success, String error) { source.setLastTestedAt(Instant.now()); source.setLastTestSuccess(success); source.setLastTestError(error); sources.save(source); }
  private void audit(String operator, boolean success, long latency, DataSource source) { auditService.record(operator, "DATA_SOURCE_CONNECTION_TEST", "data-sources:" + source.getId(), "success=" + success + " databaseType=" + databaseType(source) + " latencyMs=" + latency); }
  private String classify(Exception e) { String message = Objects.toString(e.getMessage(), "connection test failed"); if (message.length() > 180) message = message.substring(0, 180); return message.replaceAll("(?i)(password|secret|token)\\s*=[^,; ]*", "$1=[REDACTED]"); }
  private record JdbcRuntime(String type, javax.sql.DataSource dataSource, JsonNode config, int timeoutSeconds, int maxRows, int maxBytes) {}
}
