package com.gmweb.service;

import com.gmweb.security.TenantContext;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Service;

/** Bounded hash join over two authorized, published query results. */
@Service
public class FederatedQueryService {
  private final QueryEngineService queries;
  private final AuditService audit;

  public FederatedQueryService(QueryEngineService queries, AuditService audit) {
    this.queries = queries;
    this.audit = audit;
  }

  public Map<String, Object> preview(Map<String, Object> body) {
    Config config = config(body);
    Sources sources = load(config);
    return Map.of(
        "allowed",
        true,
        "joinType",
        config.joinType,
        "leftQueryKey",
        config.leftQuery,
        "rightQueryKey",
        config.rightQuery,
        "leftColumns",
        sources.left.columns(),
        "rightColumns",
        sources.right.columns(),
        "leftRows",
        sources.left.rows().size(),
        "rightRows",
        sources.right.rows().size(),
        "maxRows",
        config.maxRows,
        "plan",
        "authorized bounded hash join; no cross-source SQL");
  }

  public Map<String, Object> run(Map<String, Object> body) {
    long started = System.nanoTime();
    Config config = config(body);
    Sources sources = load(config);
    List<Map<String, Object>> rows = join(config, sources);
    List<String> columns = new ArrayList<>(sources.left.columns());
    sources.right.columns().forEach(column -> columns.add("right." + column));
    long latency = (System.nanoTime() - started) / 1_000_000;
    audit.record(
        Objects.toString(TenantContext.actor(), "self-service"),
        "FEDERATED_QUERY",
        config.leftQuery + "+" + config.rightQuery,
        "resultRows=" + rows.size() + ",latencyMs=" + latency);
    return Map.of(
        "columns",
        columns,
        "rows",
        rows,
        "total",
        rows.size(),
        "leftCached",
        sources.left.cached(),
        "rightCached",
        sources.right.cached(),
        "joinType",
        config.joinType,
        "latencyMs",
        latency,
        "masked",
        true);
  }

  private Sources load(Config config) {
    Map<String, Object> request =
        Map.of("page", 0, "pageSize", config.maxRows, "cache", config.cache);
    QueryEngineService.QueryPage left = queries.runPublished(config.leftQuery, request);
    QueryEngineService.QueryPage right = queries.runPublished(config.rightQuery, request);
    return new Sources(
        left,
        right,
        key(left.columns(), config.leftKey, "leftKey"),
        key(right.columns(), config.rightKey, "rightKey"));
  }

  private List<Map<String, Object>> join(Config config, Sources sources) {
    Map<Object, List<Map<String, Object>>> index = new HashMap<>();
    for (Map<String, Object> row : sources.right.rows()) {
      Object key = canonical(row.get(sources.rightKey));
      if (key != null) index.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
    }
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Map<String, Object> left : sources.left.rows()) {
      if (rows.size() >= config.maxRows) break;
      Object key = canonical(left.get(sources.leftKey));
      List<Map<String, Object>> matches =
          key == null ? List.of() : index.getOrDefault(key, List.of());
      if (matches.isEmpty() && "LEFT".equals(config.joinType)) {
        rows.add(merge(left, Map.of(), sources.right.columns()));
      }
      for (Map<String, Object> right : matches) {
        if (rows.size() >= config.maxRows) break;
        rows.add(merge(left, right, sources.right.columns()));
      }
    }
    return rows;
  }

  private Map<String, Object> merge(
      Map<String, Object> left, Map<String, Object> right, List<String> columns) {
    Map<String, Object> row = new LinkedHashMap<>(left);
    columns.forEach(column -> row.put("right." + column, right.get(column)));
    return row;
  }

  private String key(List<String> columns, String requested, String label) {
    return columns.stream()
        .filter(column -> column.equalsIgnoreCase(requested))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException(label + " is not selected by the query"));
  }

  private Object canonical(Object value) {
    return value instanceof Number
        ? new BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
        : value;
  }

  private Config config(Map<String, Object> body) {
    if (body == null)
      throw new IllegalArgumentException("Federated query configuration is required");
    String join =
        Objects.toString(body.getOrDefault("joinType", "LEFT"), "LEFT").toUpperCase(Locale.ROOT);
    if (!Set.of("INNER", "LEFT").contains(join))
      throw new IllegalArgumentException("joinType is invalid");
    int max = Integer.parseInt(String.valueOf(body.getOrDefault("maxRows", 500)));
    if (max < 1 || max > 1000) throw new IllegalArgumentException("maxRows is out of range");
    return new Config(
        required(body, "leftQueryKey"),
        required(body, "rightQueryKey"),
        required(body, "leftKey"),
        required(body, "rightKey"),
        join,
        max,
        Boolean.TRUE.equals(body.get("cache")));
  }

  private String required(Map<String, Object> body, String key) {
    String value = Objects.toString(body.get(key), "").trim();
    if (value.isEmpty()) throw new IllegalArgumentException(key + " is required");
    return value;
  }

  private record Config(
      String leftQuery,
      String rightQuery,
      String leftKey,
      String rightKey,
      String joinType,
      int maxRows,
      boolean cache) {}

  private record Sources(
      QueryEngineService.QueryPage left,
      QueryEngineService.QueryPage right,
      String leftKey,
      String rightKey) {}
}
