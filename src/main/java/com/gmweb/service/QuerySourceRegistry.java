package com.gmweb.service;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Tuple;
import jakarta.persistence.criteria.*;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Whitelisted JPA projections available to the declarative query engine (roadmap 4.3).
 *
 * <p>Only sources registered here can be queried, and only the attributes declared in the
 * registry can be selected, filtered, sorted or aggregated. A query definition can never
 * name an arbitrary entity or column, which is what keeps the query DSL from becoming a
 * generic SQL injection surface.
 */
@Service
public class QuerySourceRegistry {
  public record Source(String key, Class<?> entity, String tenantAttribute, List<FieldSpec> fields) {}

  public record FieldSpec(String name, String attribute, String type, boolean filterable, boolean sortable,
      boolean exportable, boolean aggregatable) {}

  private final Map<String, Source> sources = new LinkedHashMap<>();

  public QuerySourceRegistry() {
    register("players", Player.class, "tenantId", List.of(
        field("id", "id", "LONG", false, true, true, false),
        field("accountId", "accountId", "STRING", true, true, true, false),
        field("nickname", "nickname", "STRING", true, true, true, false),
        field("status", "status", "STRING", true, true, true, true),
        field("level", "level", "INT", true, true, true, true),
        field("gold", "gold", "LONG", true, true, true, true)));
    register("audit-logs", AuditLog.class, "tenantId", List.of(
        field("id", "id", "LONG", false, true, true, false),
        field("operator", "operator", "STRING", true, true, true, true),
        field("action", "action", "STRING", true, true, true, true),
        field("target", "target", "STRING", true, true, true, false),
        field("traceId", "traceId", "STRING", true, true, true, false),
        field("createdAt", "createdAt", "INSTANT", true, true, true, false)));
    register("operation-tasks", OperationTask.class, "tenantId", List.of(
        field("id", "id", "LONG", false, true, true, false),
        field("operationKind", "operationKind", "STRING", true, true, true, true),
        field("status", "status", "STRING", true, true, true, true),
        field("operatorName", "operatorName", "STRING", true, true, true, true),
        field("targetCount", "targetCount", "INT", true, true, true, true),
        field("createdAt", "createdAt", "INSTANT", true, true, true, false)));
    register("usage-events", UsageEvent.class, "tenantId", List.of(
        field("id", "id", "LONG", false, true, true, false),
        field("usageKey", "usageKey", "STRING", true, true, true, true),
        field("quantity", "quantity", "LONG", true, true, true, true),
        field("actor", "actor", "STRING", true, true, true, false),
        field("recordedAt", "recordedAt", "INSTANT", true, true, true, false)));
    register("export-jobs", ExportJob.class, "tenantId", List.of(
        field("id", "id", "LONG", false, true, true, false),
        field("queryKey", "queryKey", "STRING", true, true, true, true),
        field("status", "status", "STRING", true, true, true, true),
        field("requestedBy", "requestedBy", "STRING", true, true, true, true),
        field("rowCount", "rowCount", "INT", true, true, true, true),
        field("createdAt", "createdAt", "INSTANT", true, true, true, false)));
  }

  public Source require(String key) {
    Source source = sources.get(key);
    if (source == null) throw new IllegalArgumentException("Query source is not registered: " + key);
    return source;
  }

  public Optional<Source> find(String key) {
    return Optional.ofNullable(sources.get(key));
  }

  public Set<String> keys() {
    return Collections.unmodifiableSet(sources.keySet());
  }

  private void register(String key, Class<?> entity, String tenantAttribute, List<FieldSpec> fields) {
    sources.put(key, new Source(key, entity, tenantAttribute, List.copyOf(fields)));
  }

  private static FieldSpec field(String name, String attribute, String type, boolean filterable, boolean sortable,
      boolean exportable, boolean aggregatable) {
    return new FieldSpec(name, attribute, type, filterable, sortable, exportable, aggregatable);
  }
}
