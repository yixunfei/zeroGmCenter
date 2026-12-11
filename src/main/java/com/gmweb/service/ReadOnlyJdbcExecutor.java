package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class ReadOnlyJdbcExecutor {
  private final JdbcDialectRegistry dialects;

  public ReadOnlyJdbcExecutor(JdbcDialectRegistry dialects) { this.dialects = dialects; }

  public Map<String, Object> test(String type, DataSource dataSource) throws Exception {
    JdbcDialect dialect = dialects.require(type);
    dialect.validateConnection(dataSource);
    return new LinkedHashMap<>(Map.of("sourceType", "SQL_READONLY", "databaseType", dialect.databaseType()));
  }

  public Map<String, Object> query(String type, DataSource dataSource, JsonNode config, Map<String, Object> input,
      int timeout, int maxRows, int maxBytes) {
    JdbcDialect dialect = dialects.require(type);
    String sql = text(config, "query");
    validateSql(sql, config);
    NamedParameterJdbcTemplate jdbc = new NamedParameterJdbcTemplate(dataSource);
    jdbc.getJdbcTemplate().setQueryTimeout(timeout);
    MapSqlParameterSource params = new MapSqlParameterSource();
    input.forEach((key, value) -> {
      if (!key.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IllegalArgumentException("SQL parameter is invalid: " + key);
      params.addValue(key, value);
    });
    List<Map<String, Object>> rows = jdbc.query(sql, params, (ResultSet rs) -> {
      List<Map<String, Object>> result = new ArrayList<>();
      int bytes = 2;
      while (rs.next()) {
        if (result.size() >= maxRows) break;
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
          Object value = rs.getObject(i);
          row.put(rs.getMetaData().getColumnLabel(i), value);
          bytes += String.valueOf(value).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
          if (bytes > maxBytes) throw new IllegalArgumentException("SQL result exceeds maxBytes");
        }
        result.add(row);
      }
      return result;
    });
    return Map.of("rows", rows, "databaseType", dialect.databaseType());
  }

  static void validateSql(String sql, JsonNode config) {
    String value = sql.trim();
    if (!value.matches("(?is)^select\\b.*") || value.contains(";")
        || value.matches("(?s).*--.*|.*//.*|.*\\/\\*.*\\*\\/.*")) {
      throw new IllegalArgumentException("Only one comment-free SELECT statement is allowed");
    }
    if (value.matches("(?is).*\\b(insert|update|delete|drop|alter|truncate|merge|create|grant|revoke|call|exec|execute|into|for\\s+update)\\b.*")) {
      throw new IllegalArgumentException("SQL contains a write or unsafe keyword");
    }
    Set<String> tables = names(config, "tableWhitelist");
    Set<String> columns = names(config, "columnWhitelist");
    Matcher tableMatcher = Pattern.compile("(?i)\\b(?:from|join)\\s+([a-zA-Z_][\\w.]*)").matcher(value);
    while (tableMatcher.find()) if (!tables.contains(tableMatcher.group(1).toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("Table is not allow-listed");
    Matcher columnMatcher = Pattern.compile("(?i)(?:select\\s+|where\\s+|and\\s+|or\\s+|order\\s+by\\s+|group\\s+by\\s+|,)\\s*([a-zA-Z_][\\w.]*)").matcher(value);
    while (columnMatcher.find()) {
      String column = columnMatcher.group(1).toLowerCase(Locale.ROOT);
      if (!Set.of("as", "asc", "desc", "nulls", "from").contains(column) && !columns.isEmpty() && !columns.contains(column)) throw new IllegalArgumentException("Column is not allow-listed");
    }
  }

  private static Set<String> names(JsonNode node, String key) {
    Set<String> result = new HashSet<>(); JsonNode array = node.get(key);
    if (array != null && array.isArray()) array.forEach(value -> result.add(value.asText().toLowerCase(Locale.ROOT)));
    return result;
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || !value.isTextual() || value.asText().isBlank()) throw new IllegalArgumentException("Data source config requires " + field);
    return value.asText();
  }
}
