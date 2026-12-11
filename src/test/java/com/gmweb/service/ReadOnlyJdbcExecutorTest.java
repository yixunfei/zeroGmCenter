package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReadOnlyJdbcExecutorTest {
  @Test
  void executesReadOnlyQueryThroughH2Pool() throws Exception {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl("jdbc:h2:mem:executor-test;DB_CLOSE_DELAY=-1");
    config.setUsername("sa");
    config.setMaximumPoolSize(2);
    try (HikariDataSource pool = new HikariDataSource(config)) {
      try (Connection connection = pool.getConnection()) {
        connection.createStatement().execute("create table players(id bigint, nickname varchar(50))");
        connection.createStatement().execute("insert into players values (7, 'neo')");
      }
      ReadOnlyJdbcExecutor executor = new ReadOnlyJdbcExecutor(new JdbcDialectRegistry());
      var result = executor.query("H2", pool, new ObjectMapper().readTree("{\"query\":\"select id,nickname from players where id=:id\",\"tableWhitelist\":[\"players\"]}"), Map.of("id", 7), 5, 10, 10000);
      assertThat(result.get("databaseType")).isEqualTo("H2");
      assertThat((java.util.List<?>) result.get("rows")).hasSize(1);
    }
  }
}
