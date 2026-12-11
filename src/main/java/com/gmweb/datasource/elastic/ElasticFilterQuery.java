package com.gmweb.datasource.elastic;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.ConditionGroup;
import com.gmweb.datasource.NestedConditionScopes;
import com.gmweb.datasource.QuerySafety;
import java.util.*;

final class ElasticFilterQuery {
  private final List<Object> predicates = new ArrayList<>();
  private final Map<String, ElasticFilterQuery> nested = new LinkedHashMap<>();

  static Object compile(List<Filter> filters, List<Field> metadata, ElasticFieldMapping mapping) {
    return compile(filters, null, metadata, mapping);
  }

  static Object compile(List<Filter> filters, ConditionGroup group, List<Field> metadata, ElasticFieldMapping mapping) {
    ElasticFilterQuery root = new ElasticFilterQuery();
    for (Filter filter : filters) {
      if (filter.requirement() == Filter.Requirement.ENFORCED_ROOT && !mapping.mappedInEveryIndex(filter.field()))
        throw new IllegalArgumentException("范围或固定条件需要在各索引中存在相同的字段映射");
      ElasticFilterQuery scope = root;
      for (String path : mapping.nestedPaths(filter.field()))
        scope = scope.nested.computeIfAbsent(path, unused -> new ElasticFilterQuery());
      scope.predicates.add(predicate(filter, QuerySafety.field(metadata, filter.field())));
    }
    if (group != null) {
      root.predicates.add(group(group, metadata, mapping, List.of()));
    }
    return root.query();
  }

  private static Object group(ConditionGroup group, List<Field> metadata, ElasticFieldMapping mapping, List<String> scope) {
    List<String> element = NestedConditionScopes.scope(group, mapping::nestedPaths, scope);
    List<Object> filters = new ArrayList<>();
    for (Filter filter : group.filters()) {
      NestedConditionScopes.requireFieldScope(mapping.nestedPaths(filter.field()), element);
      filters.add(predicate(filter, QuerySafety.field(metadata, filter.field())));
    }
    for (ConditionGroup child : group.groups()) filters.add(group(child, metadata, mapping, element));
    Object query = group.logic().conjunction() ? Map.of("bool", Map.of("filter", filters))
        : Map.of("bool", Map.of("should", filters, "minimum_should_match", 1));
    for (int index = element.size() - 1; index >= scope.size(); index--)
      query = nested(element.get(index), query);
    return query;
  }

  private Object query() {
    List<Object> filters = new ArrayList<>(predicates);
    nested.forEach((path, scope) -> filters.add(nested(path, scope.query())));
    return Map.of("bool", Map.of("filter", filters));
  }

  private static Object nested(String path, Object query) {
    return Map.of("nested", Map.of("path", path, "query", query, "score_mode", "none", "ignore_unmapped", true));
  }

  private static Object predicate(Filter filter, Field field) {
    String name = filter.field();
    Object exists = Map.of("exists", Map.of("field", name));
    if (filter.operator() == Operator.IS_NULL) return Map.of("bool", Map.of("must_not", exists));
    if (filter.operator() == Operator.NOT_NULL) return exists;
    if (!filter.usesRelativeTime() && filter.timeBounds() != null) {
      if (filter.operator() != Operator.GTE || field.type() != ValueType.DATETIME)
        throw new IllegalArgumentException("时间桶明细需要日期时间字段，请检查来源字段映射");
      var bounds = filter.requireTimeBounds();
      // One range requires the same indexed value to satisfy both bounds on an array-valued field.
      return Map.of("range", Map.of(name, Map.of("gte", bounds.startInclusive().toString(),
          "lt", bounds.endExclusive().toString(), "format", "strict_date_optional_time_nanos")));
    }
    if (filter.usesRelativeTime()) {
      var bounds = filter.requireTimeBounds();
      return Map.of("range", Map.of(name, Map.of("gte", bounds.startInclusive().toString(), "lt", bounds.endExclusive().toString())));
    }
    if (filter.operator() == Operator.IN) return Map.of("terms", Map.of(name,
        ((List<?>) filter.value()).stream().map(value -> QuerySafety.value(field, value)).toList()));
    Object value = QuerySafety.value(field, filter.value());
    if (filter.operator() == Operator.EQ) return Map.of("term", Map.of(name, value));
    if (filter.operator() == Operator.NE) return Map.of("bool", Map.of("filter", exists, "must_not", Map.of("term", Map.of(name, value))));
    return Map.of("range", Map.of(name, Map.of(filter.operator().name().toLowerCase(Locale.ROOT), value)));
  }
}
