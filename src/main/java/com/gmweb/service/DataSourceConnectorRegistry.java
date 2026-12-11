package com.gmweb.service;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/** Central catalogue; unavailable connectors are explicit rather than silently accepted. */
@Component
public class DataSourceConnectorRegistry {
  private final Map<String, DataSourceConnectorCapability> capabilities;

  public DataSourceConnectorRegistry(JdbcDialectRegistry jdbcDialects) {
    Function<String, DataSourceConnectorCapability> jdbc = type -> new DataSourceConnectorCapability(
        type, type, "JDBC", true, true, true, "READ_ONLY", "AVAILABLE", "");
    capabilities = Map.ofEntries(
        Map.entry("MYSQL", jdbc.apply("MYSQL")),
        Map.entry("TIDB", new DataSourceConnectorCapability("TIDB", "TiDB（MySQL 兼容）", "JDBC_MYSQL", true, true, true,
            "COMPATIBLE", "AVAILABLE", "使用受控 MySQL JDBC 只读连接器；需要 TiDB 服务端兼容性确认")),
        Map.entry("POSTGRESQL", jdbc.apply("POSTGRESQL")),
        Map.entry("TIMESCALEDB", new DataSourceConnectorCapability("TIMESCALEDB", "TimescaleDB（PostgreSQL 兼容）", "JDBC_POSTGRESQL", true, true, true,
            "COMPATIBLE", "AVAILABLE", "使用受控 PostgreSQL JDBC 只读连接器；Timescale 扩展能力需服务端确认")),
        Map.entry("H2", new DataSourceConnectorCapability("H2", "H2（本地演示）", "JDBC", true, true, true,
            "DEMO_ONLY", "AVAILABLE", "仅用于本地开发和演示，不建议作为企业外部数据源")),
        Map.entry("HTTP_JSON", new DataSourceConnectorCapability("HTTP_JSON", "受控 HTTP API", "HTTPS", true, true, true,
            "BUILT_IN", "AVAILABLE", "通过已登记的远程连接调用；客户端不能提交任意 URL")),
        Map.entry("MONGODB", legacyManagedOnly("MONGODB", "MongoDB", "MONGODB")),
        Map.entry("CLICKHOUSE", legacyManagedOnly("CLICKHOUSE", "ClickHouse", "CLICKHOUSE")),
        Map.entry("ELASTICSEARCH", legacyManagedOnly("ELASTICSEARCH", "Elasticsearch", "ELASTICSEARCH")),
        Map.entry("HIVE", unavailable("HIVE", "Hive", "HIVE")));
    if (!jdbcDialects.keys().contains("MYSQL")) throw new IllegalStateException("MYSQL connector is required");
  }

  private static DataSourceConnectorCapability unavailable(String type, String name, String protocol) {
    return new DataSourceConnectorCapability(type, name, protocol, false, true, false, "UNAVAILABLE", "UNAVAILABLE",
        "当前构建未安装受控连接器或驱动；请安装并注册企业连接器后再启用");
  }

  private static DataSourceConnectorCapability legacyManagedOnly(String type, String name, String protocol) {
    return new DataSourceConnectorCapability(type, name, protocol, false, true, false, "LEGACY_UNSUPPORTED", "UNAVAILABLE",
        "旧固定查询路径不支持此类型；请使用数据平台连接器完成连接、字段发现和查询");
  }

  public DataSourceConnectorCapability require(String type) {
    String normalized = normalize(type);
    DataSourceConnectorCapability capability = capabilities.get(normalized);
    if (capability == null) throw new IllegalArgumentException("databaseType is not supported: " + normalized);
    return capability;
  }

  public List<Map<String, Object>> list() {
    return capabilities.values().stream().sorted(java.util.Comparator.comparing(DataSourceConnectorCapability::databaseType))
        .map(DataSourceConnectorCapability::asMap).toList();
  }

  public String normalize(String type) {
    return type == null || type.isBlank() ? "MYSQL" : type.trim().toUpperCase(Locale.ROOT);
  }
}
