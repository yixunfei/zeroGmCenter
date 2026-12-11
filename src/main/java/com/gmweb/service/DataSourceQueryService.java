package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.DataSource;
import com.gmweb.model.QueryDefinition;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.security.TenantContext;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Runs a published query definition against a registered HTTP or read-only JDBC source. */
@Component
public class DataSourceQueryService {
  private final DataSourceExecutionService execution;
  private final ObjectMapper mapper;
  private final DataSourceRepository sources;

  @Autowired
  public DataSourceQueryService(DataSourceExecutionService execution, ObjectMapper mapper, DataSourceRepository sources) {
    this.execution = execution;
    this.mapper = mapper;
    this.sources = sources;
  }

  public QueryEngineService.QueryPage run(QueryDefinition definition, Map<String,Object> request) {
    return run(ExternalQueryInput.of(definition), request);
  }

  /** Executes the external branch from a captured value; the repository is never re-read. */
  public QueryEngineService.QueryPage run(ExternalQueryInput input, Map<String,Object> request) {
    DataSource source = sources.findByTenantIdAndId(TenantContext.require(), parseSourceId(input.sourceRef())).orElseThrow(() -> new IllegalArgumentException("Data source not found"));
    if (!source.isEnabled()) throw new IllegalStateException("Data source is disabled");
    Map<String,Object> parameters = new LinkedHashMap<>();
    Object supplied = request == null ? null : request.get("parameters");
    if (supplied instanceof Map<?,?> map) map.forEach((key, value) -> parameters.put(String.valueOf(key), value));
    Object raw = execution.execute(source.getId(), parameters).block(Duration.ofSeconds(30));
    List<Map<String,Object>> rows = rows(raw);
    Map<String,Object> spec = read(input.definitionJson());
    List<String> columns = columns(spec, rows);
    List<Map<String,Object>> projected = new ArrayList<>();
    for (Map<String,Object> row : rows) {
      Map<String,Object> out = new LinkedHashMap<>();
      for (String column : columns) {
        row.entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase(column)).findFirst().ifPresent(entry -> out.put(column, entry.getValue()));
      }
      projected.add(out);
    }
    int page = request == null ? 0 : number(request.get("page"), 0);
    int pageSize = Math.max(1, Math.min(1000, request == null ? 20 : number(request.get("pageSize"), 20)));
    if (page < 0) throw new IllegalArgumentException("page is out of range");
    int from = (int) Math.min(projected.size(), (long) page * pageSize);
    int to = Math.min(projected.size(), from + pageSize);
    return new QueryEngineService.QueryPage(columns, projected.subList(from, to), projected.size(), page, pageSize, List.of(), false);
  }

  public void validate(QueryDefinition definition) {
    validate(ExternalQueryInput.of(definition));
  }

  public void validate(ExternalQueryInput input) {
    parseSourceId(input.sourceRef());
    selectedFields(input);
  }

  public List<String> selectedFields(QueryDefinition definition) {
    return selectedFields(ExternalQueryInput.of(definition));
  }

  public List<String> selectedFields(ExternalQueryInput input) {
    Object fields = read(input.definitionJson()).get("fields");
    if (!(fields instanceof Collection<?> collection) || collection.isEmpty())
      throw new IllegalArgumentException("External queries require an explicit non-empty fields array");
    List<String> selected = collection.stream().map(String::valueOf).toList();
    if (selected.stream().anyMatch(String::isBlank) || new HashSet<>(selected).size() != selected.size())
      throw new IllegalArgumentException("Query fields must be non-empty and unique");
    return selected;
  }

  private long parseSourceId(String ref) {
    try { return Long.parseLong(Objects.toString(ref, "")); }
    catch (Exception e) { throw new IllegalArgumentException("sourceRef must reference a registered data source"); }
  }

  private List<Map<String,Object>> rows(Object raw) {
    Object value = raw;
    if (raw instanceof Map<?,?> map && map.containsKey("rows")) value = map.get("rows");
    if (value instanceof Collection<?> collection) {
      List<Map<String,Object>> result = new ArrayList<>();
      for (Object item : collection) if (item instanceof Map<?,?> map) {
        Map<String,Object> row = new LinkedHashMap<>(); map.forEach((key, v) -> row.put(String.valueOf(key), v)); result.add(row);
      }
      return result;
    }
    if (raw instanceof Map<?,?> map) {
      Map<String,Object> row = new LinkedHashMap<>(); map.forEach((key, v) -> row.put(String.valueOf(key), v)); return List.of(row);
    }
    return List.of();
  }

  private List<String> columns(Map<String,Object> spec, List<Map<String,Object>> rows) {
    Object fields = spec.get("fields");
    if (fields instanceof Collection<?> collection) return collection.stream().map(String::valueOf).toList();
    return rows.isEmpty() ? List.of() : new ArrayList<>(rows.get(0).keySet());
  }

  @SuppressWarnings("unchecked") private Map<String,Object> read(String json) {
    Map<String,Object> value;
    try { value = mapper.readValue(json == null ? "{}" : json, Map.class); }
    catch (Exception e) { throw new IllegalArgumentException("Query definition JSON is invalid"); }
    // A JSON literal null parses to Java null; every caller needs a document object.
    if (value == null) throw new IllegalArgumentException("Query definition JSON is invalid");
    return value;
  }
  private int number(Object value, int fallback) { try { return value == null ? fallback : Integer.parseInt(String.valueOf(value)); } catch (Exception e) { return fallback; } }
}
