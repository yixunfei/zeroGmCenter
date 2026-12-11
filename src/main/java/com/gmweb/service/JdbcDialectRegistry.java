package com.gmweb.service;

import java.sql.Connection;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

@Component
public class JdbcDialectRegistry {
  private final Map<String, JdbcDialect> dialects = Map.of(
      "MYSQL", probe("MYSQL"),
      "H2", probe("H2"),
      "POSTGRESQL", probe("POSTGRESQL"),
      "TIDB", probe("TIDB"),
      "TIMESCALEDB", probe("TIMESCALEDB"));

  public JdbcDialect require(String type) {
    JdbcDialect dialect = dialects.get(type == null ? "" : type.toUpperCase(Locale.ROOT));
    if (dialect == null) throw new IllegalArgumentException("databaseType is not supported");
    return dialect;
  }

  public Set<String> keys() { return dialects.keySet(); }

  private JdbcDialect probe(String name) {
    return new JdbcDialect() {
      @Override public String databaseType() { return name; }
      @Override public void validateConnection(DataSource dataSource) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
          if (!connection.isValid(10)) throw new IllegalArgumentException("database connection is not valid");
          connection.setReadOnly(true);
        }
      }
    };
  }
}
