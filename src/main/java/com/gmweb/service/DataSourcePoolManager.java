package com.gmweb.service;

import com.gmweb.model.DataSource;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Owns bounded pools for saved external data sources. Keys include tenant and configuration. */
@Component
public class DataSourcePoolManager {
  private final Map<String, HikariDataSource> pools = new ConcurrentHashMap<>();
  private final int maximumPoolSize;
  private final long connectionTimeoutMs;
  private final long idleTimeoutMs;
  private final long maxLifetimeMs;

  public DataSourcePoolManager(
      @Value("${app.sql-readonly.pool.maximum-size:5}") int maximumPoolSize,
      @Value("${app.sql-readonly.pool.connection-timeout-ms:5000}") long connectionTimeoutMs,
      @Value("${app.sql-readonly.pool.idle-timeout-ms:600000}") long idleTimeoutMs,
      @Value("${app.sql-readonly.pool.max-lifetime-ms:1800000}") long maxLifetimeMs) {
    this.maximumPoolSize = Math.max(1, Math.min(maximumPoolSize, 20));
    this.connectionTimeoutMs = Math.max(250, Math.min(connectionTimeoutMs, 30000));
    this.idleTimeoutMs = Math.max(10000, Math.min(idleTimeoutMs, 3600000));
    this.maxLifetimeMs = Math.max(30000, Math.min(maxLifetimeMs, 7200000));
  }

  public javax.sql.DataSource get(DataSourceConfig config) {
    String key = config.poolKey();
    return pools.computeIfAbsent(key, ignored -> create(config));
  }

  public int poolCount() { return pools.size(); }

  private HikariDataSource create(DataSourceConfig config) {
    HikariConfig hikari = new HikariConfig();
    hikari.setJdbcUrl(config.url());
    hikari.setUsername(config.username());
    hikari.setPassword(config.password());
    hikari.setMaximumPoolSize(maximumPoolSize);
    hikari.setMinimumIdle(0);
    hikari.setConnectionTimeout(connectionTimeoutMs);
    hikari.setValidationTimeout(Math.min(connectionTimeoutMs, 5000));
    hikari.setIdleTimeout(idleTimeoutMs);
    hikari.setMaxLifetime(maxLifetimeMs);
    hikari.setPoolName("gm-ds-" + config.dataSourceId());
    hikari.setInitializationFailTimeout(-1);
    return new HikariDataSource(hikari);
  }

  @PreDestroy
  public void close() {
    pools.values().forEach(HikariDataSource::close);
    pools.clear();
  }

  public record DataSourceConfig(long tenantId, long dataSourceId, String databaseType, String url,
      String username, String password, String fingerprint) {
    public String poolKey() {
      return tenantId + ":" + dataSourceId + ":" + databaseType + ":" + url + ":" + username + ":" + fingerprint;
    }

    public static String fingerprint(DataSource source) {
      String input = source.getDatabaseType() + "|" + source.getDatabaseUrl() + "|" + source.getDatabaseUsername()
          + "|" + source.getPasswordSecretReferenceId() + "|" + source.getConfigJson();
      try {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
      } catch (Exception e) {
        throw new IllegalStateException("Unable to fingerprint data source", e);
      }
    }
  }
}
