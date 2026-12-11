package com.gmweb.routing;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.service.FieldPolicyService;
import java.util.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

@Component
public class DatasetFieldAccess {
  private final FieldPolicyService policies;
  public DatasetFieldAccess(FieldPolicyService policies) { this.policies = policies; }
  public String resource(long dataset) { return "dataset:" + dataset; }

  /** Field gate for ordinary index reads. Any matching enabled policy uses the full checks. */
  void requireSearchIndexPreview(long dataset, PreviewRequest request) {
    var search = searchFields(request.allFilters(), request.sort(), nestedScopes(request));
    var involved = new HashSet<>(request.fields());
    involved.addAll(search);
    String policyResource = resource(dataset);
    if (policies.hasEnabledPolicy(policyResource, involved)) {
      requireFields(policyResource, request.fields(), search);
    }
  }

  public void require(long dataset, PreviewRequest request) {
    require(dataset, request.fields(), request.allFilters(), request.sort(), nestedScopes(request));
    if (request.aggregation() != null) {
      Set<String> aggregated = new HashSet<>(request.aggregation().groups());
      request.aggregation().metrics().stream().filter(metric -> metric.field() != null).forEach(metric -> aggregated.add(metric.field()));
      for (String name : aggregated) {
        var view = policies.decide(resource(dataset), name, FieldPolicyService.Action.VIEW);
        if (!view.allowed() || view.masked() || !policies.decide(resource(dataset), name, FieldPolicyService.Action.SEARCH).allowed())
          throw new AccessDeniedException("字段不允许聚合或分组（含脱敏限制）: " + name);
      }
    }
  }
  /**
   * Shared pure field-policy gate over a logical projection/filters/sort set, reused by the multi-target planner so
   * both plan shapes take the same VIEW/SEARCH decisions. Callers own higher-level checks (for example aggregation).
   * The ORDERED stable key is an extra SEARCH field of the five-argument variant (design §3.2/M38).
   */
  public void require(long dataset, List<String> fields, List<Filter> filters, List<Sort> sort) {
    require(dataset, fields, filters, sort, List.of());
  }

  /**
   * ORDERED variant (H05-MULTI-TARGET-READ-ORDERED R1, design §3.2/M38): the stable key fields are read and compared
   * like sort fields, so each of them must carry a SEARCH decision as well; a stable key field without SEARCH is
   * refused here instead of being read through a physical column name. This is the single implementation; the
   * four-argument variant delegates to it with an empty stable key.
   */
  public void require(long dataset, List<String> fields, List<Filter> filters, List<Sort> sort, List<String> stableKey) {
    requireFields(resource(dataset), fields, searchFields(filters, sort, stableKey));
  }

  private static List<String> nestedScopes(PreviewRequest request) {
    return request.filterGroup() != null && request.filterGroup().hasNestedScope()
        ? request.filterGroup().scopeFields() : List.of();
  }

  private static Set<String> searchFields(List<Filter> filters, List<Sort> sort, List<String> stableKey) {
    Set<String> search = new HashSet<>();
    filters.forEach(filter -> search.add(filter.field()));
    sort.forEach(item -> search.add(item.field()));
    if (stableKey != null) search.addAll(stableKey);
    return search;
  }

  private void requireFields(String policyResource, List<String> fields, Set<String> search) {
    for (String field : fields) if (!policies.decide(policyResource, field, FieldPolicyService.Action.VIEW).allowed())
      throw new AccessDeniedException("没有读取字段的权限: " + field);
    for (String field : search) if (!policies.decide(policyResource, field, FieldPolicyService.Action.SEARCH).allowed())
      throw new AccessDeniedException("没有筛选或排序字段的权限: " + field);
  }
  public List<Field> visible(long dataset, List<Field> fields) {
    return fields.stream().filter(field -> policies.decide(resource(dataset), field.name(), FieldPolicyService.Action.VIEW).allowed()).toList();
  }
  /** Effective VIEW decisions used to project a detail result. */
  public Map<String, FieldPolicyService.Decision> viewDecisions(long dataset, List<String> fields) {
    return Map.copyOf(policies.decideViews(resource(dataset), Set.copyOf(fields)));
  }
  public List<Field> queryFields(long dataset, List<Field> fields) {
    return fields.stream().filter(field -> policies.decide(resource(dataset), field.name(),
        field.filterOnly() ? FieldPolicyService.Action.SEARCH : FieldPolicyService.Action.VIEW).allowed()).toList();
  }
}
