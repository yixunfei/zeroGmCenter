package com.gmweb.routing;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.cache.PreviewCachePolicySnapshot;
import com.gmweb.routing.cache.PreviewCachePolicySnapshot.FieldDecisionPair;
import com.gmweb.service.FieldPolicyService;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class DatasetResultMapper {
  private final FieldPolicyService policies;
  private final DatasetFieldAccess access;
  public DatasetResultMapper(FieldPolicyService policies, DatasetFieldAccess access) { this.policies = policies; this.access = access; }
  /** Shared policy fingerprint of a dataset, reused by any plan shape (single or multi target). */
  public String datasetPolicyStamp(DatasetView dataset) {
    String resource = access.resource(dataset.id());
    return dataset.fields().stream().map(field -> {
      var decision = fieldDecisions(resource, field.name());
      return field.name() + ":" + decision.view() + ":" + decision.search();
    }).toList().toString();
  }

  /** Captures the decisions checked by a stream guard and used for row and column projection. */
  public Map<String, FieldDecisionPair> policySnapshot(DatasetQueryPlanner.Prepared plan) {
    var dataset = plan.dataset();
    String resource = access.resource(dataset.id());
    Map<String, FieldDecisionPair> snapshot = new HashMap<>();
    for (var field : dataset.fields()) snapshot.put(field.name(), fieldDecisions(resource, field.name()));
    return Map.copyOf(snapshot);
  }

  private FieldDecisionPair fieldDecisions(String resource, String field) {
    return new FieldDecisionPair(policies.decide(resource, field, FieldPolicyService.Action.VIEW),
        policies.decide(resource, field, FieldPolicyService.Action.SEARCH));
  }

  public record ProjectedBatch(List<Field> fields, List<Map<String, Object>> rows) {}

  public ProjectedBatch projectBatch(DatasetQueryPlanner.Prepared plan, PreviewRequest request,
      List<Map<String, Object>> source, Map<String, FieldDecisionPair> snapshot) {
    Map<String, FieldPolicyService.Decision> views = new HashMap<>();
    if (request.aggregation() == null) {
      for (String name : request.fields()) {
        var decision = snapshot.get(name);
        if (decision == null) throw new IllegalStateException("查询字段缺少权限裁决，请重新运行");
        views.put(name, decision.view());
      }
    }
    return new ProjectedBatch(columns(plan, request, views), rows(plan, request, source, views));
  }
  public List<Field> columns(DatasetQueryPlanner.Prepared plan, PreviewRequest request) {
    return columns(plan, request, projection(plan, request));
  }
  List<Field> columns(DatasetQueryPlanner.Prepared plan, PreviewRequest request,
      Map<String, FieldPolicyService.Decision> decisions) {
    if (request.aggregation() != null) {
      var aggregation = request.aggregation(); List<Field> columns = new ArrayList<>();
      aggregation.groups().forEach(name -> columns.add(QuerySafety.field(plan.dataset().fields(), name)));
      // Metric columns keep the stable __gm_metric_N alias: it is the machine contract used by
      // the frontend aggregation detection and persisted visualization configs. Friendly labels
      // are a UI concern and are rendered by the result table, not carried in field names.
      var output = aggregation.columns(plan.dataset().fields());
      for (int i = 0; i < aggregation.metrics().size(); i++) columns.add(output.get(aggregation.groups().size() + i));
      return columns;
    }
    return request.fields().stream().map(name -> QuerySafety.field(plan.dataset().fields(), name))
        .filter(field -> decisions.get(field.name()).allowed()).toList();
  }
  public Map<String, Object> row(DatasetQueryPlanner.Prepared plan, PreviewRequest request, Map<String, Object> source) {
    return rows(plan, request, List.of(source)).get(0);
  }
  public List<Map<String, Object>> rows(DatasetQueryPlanner.Prepared plan, PreviewRequest request, List<Map<String, Object>> source) {
    return rows(plan, request, source, projection(plan, request));
  }
  List<Map<String, Object>> rows(DatasetQueryPlanner.Prepared plan, PreviewRequest request, List<Map<String, Object>> source,
      Map<String, FieldPolicyService.Decision> decisions) {
    Map<String, String> mapping = new HashMap<>(); plan.binding().mapping().forEach(item -> mapping.put(item.logical(), item.physical()));
    return source.stream().map(raw -> translate(request, raw, mapping, decisions)).toList();
  }
  Map<String, FieldPolicyService.Decision> projection(DatasetQueryPlanner.Prepared plan, PreviewRequest request) {
    return request.aggregation() == null ? access.viewDecisions(plan.dataset().id(), request.fields()) : Map.of();
  }
  private Map<String, Object> translate(PreviewRequest request, Map<String, Object> source, Map<String, String> mapping, Map<String, FieldPolicyService.Decision> decisions) {
    Map<String, Object> translated = new LinkedHashMap<>();
    if (request.aggregation() != null) {
      var aggregation = request.aggregation(); aggregation.groups().forEach(name -> translated.put(name, source.get(mapping.get(name))));
      for (int i = 0; i < aggregation.metrics().size(); i++) translated.put(Aggregation.alias(i), source.get(Aggregation.alias(i)));
      return translated;
    }
    request.fields().forEach(name -> {
      var decision = decisions.get(name); Object value = source.get(mapping.get(name));
      if (decision.allowed()) translated.put(name, applyView(value, decision));
    });
    return translated;
  }
  /**
   * Snapshot-driven mapping entry (H07-PREVIEW-CACHE-MAPPER R1): rows and columns both consume the
   * VIEW decisions of one explicit, caller-captured {@link PreviewCachePolicySnapshot}; this entry
   * never re-decides policy, never captures or compares snapshots and never reads static context.
   * The caller owns prepare/field authorization and the A/E evidence comparison, and passes the
   * snapshot captured for this same dataset/request. Non-aggregation requests only. Every requested
   * field must carry snapshot evidence, logical metadata and a logical→physical mapping, all
   * verified before any row is produced; missing pieces fail explicitly without a partial response.
   * The result, its row list, every row map and the column list are new containers; source rows and
   * the snapshot are not mutated, and truncated/completeness/elapsedMs pass through unchanged.
   */
  public ReadResult map(DatasetQueryPlanner.Prepared plan, PreviewRequest request, ReadResult source,
      PreviewCachePolicySnapshot snapshot) {
    Objects.requireNonNull(plan, "plan is required");
    Objects.requireNonNull(request, "request is required");
    Objects.requireNonNull(source, "source is required");
    Objects.requireNonNull(snapshot, "snapshot is required");
    Objects.requireNonNull(request.fields(), "request fields are required");
    Objects.requireNonNull(plan.binding(), "plan binding is required");
    Objects.requireNonNull(plan.dataset(), "plan dataset is required");
    Objects.requireNonNull(source.rows(), "source rows are required");
    if (request.aggregation() != null) throw new IllegalArgumentException("快照映射入口仅支持非聚合请求");
    Map<String, String> mapping = new HashMap<>();
    plan.binding().mapping().forEach(item -> mapping.put(item.logical(), item.physical()));
    Map<String, PreviewCachePolicySnapshot.FieldDecisionPair> evidence = snapshot.byField();
    Map<String, Field> metadata = new LinkedHashMap<>();
    Map<String, FieldPolicyService.Decision> views = new LinkedHashMap<>();
    for (String name : request.fields()) {
      var pair = evidence.get(name);
      if (pair == null) throw new IllegalArgumentException("策略快照缺少投影字段的证据: " + name);
      metadata.put(name, QuerySafety.field(plan.dataset().fields(), name));
      if (!mapping.containsKey(name)) throw new IllegalArgumentException("数据映射缺少投影字段: " + name);
      views.put(name, pair.view());
    }
    List<Field> columns = new ArrayList<>();
    request.fields().forEach(name -> { if (views.get(name).allowed()) columns.add(metadata.get(name)); });
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Map<String, Object> raw : source.rows()) {
      Map<String, Object> translated = new LinkedHashMap<>();
      for (String name : request.fields()) {
        var view = views.get(name);
        if (view.allowed()) translated.put(name, applyView(raw.get(mapping.get(name)), view));
      }
      rows.add(translated);
    }
    return new ReadResult(columns, rows, source.truncated(), source.completeness(), source.elapsedMs());
  }
  /** Single masking conversion shared by the live path and the snapshot entry; null stays null unmasked. */
  private Object applyView(Object value, FieldPolicyService.Decision view) {
    return view.masked() && value != null ? policies.mask(value.toString(), view.maskPattern()) : value;
  }
}
