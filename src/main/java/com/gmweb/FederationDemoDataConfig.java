package com.gmweb;

import com.gmweb.model.DataSource;
import com.gmweb.model.QueryDefinition;
import com.gmweb.model.RemoteConnection;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.repo.RemoteConnectionRepository;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Reproducible local-only API + H2 federation fixtures; disabled unless explicitly enabled. */
@Configuration
@Profile("!prod")
@ConditionalOnProperty(name = "app.federation-demo.enabled", havingValue = "true")
public class FederationDemoDataConfig {
  @Bean
  CommandLineRunner federationDemoSeed(DataSourceRepository sources, RemoteConnectionRepository connections,
      QueryDefinitionRepository queries, @Value("${app.federation-demo.api-base-url:http://127.0.0.1:18081}") String apiBase) {
    return args -> {
      long tenant = 1L;
      RemoteConnection connection = connections.findByTenantIdAndName(tenant, "Federation Demo API").orElseGet(() -> {
        RemoteConnection value = new RemoteConnection();
        value.setTenantId(tenant); value.setName("Federation Demo API"); value.setBaseUrl(apiBase);
        value.setAuthType("NONE"); value.setEnabled(true); return connections.save(value);
      });
      DataSource api = sources.findByTenantIdAndName(tenant, "Federation Demo API source").orElseGet(() -> {
        DataSource value = new DataSource(); value.setTenantId(tenant); value.setName("Federation Demo API source");
        value.setSourceType("HTTP_JSON"); value.setDatabaseType("HTTP"); value.setConnectionId(connection.getId());
        value.setConfigJson("{\"path\":\"/players\"}"); value.setEnabled(true); return sources.save(value);
      });
      String jdbcUrl = "jdbc:h2:mem:federation_scores;DB_CLOSE_DELAY=-1";
      try (var c = DriverManager.getConnection(jdbcUrl, "sa", ""); Statement s = c.createStatement()) {
        s.execute("CREATE TABLE IF NOT EXISTS player_scores (player_id BIGINT PRIMARY KEY, score BIGINT NOT NULL)");
        s.execute("MERGE INTO player_scores KEY(player_id) VALUES (1,100),(2,80),(4,60)");
      }
      DataSource db = sources.findByTenantIdAndName(tenant, "Federation Demo H2 source").orElseGet(() -> {
        DataSource value = new DataSource(); value.setTenantId(tenant); value.setName("Federation Demo H2 source");
        value.setSourceType("SQL_READONLY"); value.setDatabaseType("H2"); value.setDatabaseUrl(jdbcUrl);
        value.setDatabaseUsername("sa"); value.setConfigJson("{\"query\":\"SELECT player_id, score FROM player_scores\",\"tableWhitelist\":[\"player_scores\"],\"columnWhitelist\":[\"player_id\",\"score\",\"from\",\"player_scores\",\"SELECT\"],\"queryTimeoutSeconds\":10,\"maxRows\":100,\"maxBytes\":100000}"); value.setEnabled(true); return sources.save(value);
      });
      saveQuery(queries, "federation-api-players", "Federation API players", "HTTP_JSON", api.getId().toString(), "{\"fields\":[\"id\",\"nickname\"],\"cacheable\":false}");
      saveQuery(queries, "federation-h2-scores", "Federation H2 scores", "SQL_READONLY", db.getId().toString(), "{\"fields\":[\"player_id\",\"score\"],\"cacheable\":false}");
    };
  }
  private void saveQuery(QueryDefinitionRepository repo, String key, String name, String kind, String ref, String json) {
    QueryDefinition q = repo.findByTenantIdAndQueryKey(1L, key).orElseGet(QueryDefinition::new);
    q.setTenantId(1L); q.setQueryKey(key); q.setName(name); q.setSourceKind(kind); q.setSourceRef(ref); q.setDefinitionJson(json); q.setStatus("PUBLISHED"); q.setCreatedBy("federation-demo"); repo.save(q);
  }
}
