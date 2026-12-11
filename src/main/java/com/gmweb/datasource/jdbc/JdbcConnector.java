package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

public final class JdbcConnector implements DataConnector {
  private final ConnectorType type;
  public JdbcConnector(ConnectorType type) { this.type = type; }
  @Override public ConnectorType type() { return type; }
  @Override public Capability capability() {
    return new Capability(type, type.name(), true, true, true, true, true,
        type == ConnectorType.TIMESCALEDB ? "PostgreSQL JDBC，验证 TimescaleDB 扩展" : "只读结构化查询与元数据发现");
  }
  @Override public Session open(ConnectionSettings settings, String password, long tenantId) {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(url(settings));
    config.setUsername(settings.username());
    config.setPassword(password);
    config.setMaximumPoolSize(3);
    config.setMinimumIdle(0);
    config.setConnectionTimeout(settings.timeoutSeconds() * 1000L);
    config.setValidationTimeout(Math.min(5000, settings.timeoutSeconds() * 1000L));
    config.setInitializationFailTimeout(-1);
    config.setRegisterMbeans(false);
    if (type == ConnectorType.CLICKHOUSE) {
      config.setDriverClassName("com.clickhouse.jdbc.ClickHouseDriver");
      // Keep JDBC timeouts client-side for servers that reject per-query settings in read-only mode.
      config.addDataSourceProperty("async", true);
      config.addDataSourceProperty("jdbc_sql_parser", "JAVACC");
      config.addDataSourceProperty("socket_timeout", settings.timeoutSeconds() * 1000);
      config.addDataSourceProperty("connection_timeout", settings.timeoutSeconds() * 1000);
    }
    return new JdbcSession(type, settings, new HikariDataSource(config));
  }
  private String url(ConnectionSettings settings) {
    String host = settings.host().contains(":") ? "[" + settings.host() + "]" : settings.host();
    String address = host + ":" + settings.port() + "/" + settings.databaseName();
    return switch (type) {
      case MYSQL -> "jdbc:mysql://" + address + "?sslMode=" + (settings.tls() ? "VERIFY_IDENTITY" : "DISABLED")
          + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
          + "&connectTimeout=" + settings.timeoutSeconds() * 1000 + "&socketTimeout=" + settings.timeoutSeconds() * 1000
          + "&allowMultiQueries=false&allowLoadLocalInfile=false&useCursorFetch=true&allowPublicKeyRetrieval=" + settings.allowPublicKeyRetrieval();
      case TIMESCALEDB -> "jdbc:postgresql://" + address + "?sslmode=" + (settings.tls() ? "verify-full" : "disable")
          + "&connectTimeout=" + settings.timeoutSeconds() + "&socketTimeout=" + settings.timeoutSeconds()
          + "&cancelSignalTimeout=" + settings.timeoutSeconds();
      case CLICKHOUSE -> "jdbc:clickhouse:" + (settings.tls() ? "https" : "http") + "://" + address;
      default -> throw new IllegalArgumentException("Unsupported JDBC connector");
    };
  }
}
