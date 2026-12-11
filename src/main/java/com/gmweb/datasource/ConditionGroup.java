package com.gmweb.datasource;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.gmweb.datasource.DataContract.Filter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/** A bounded boolean expression whose leaves are the existing typed field predicates. */
@JsonDeserialize(using = ConditionGroupDeserializer.class)
public record ConditionGroup(Logic logic,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Filter> filters,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ConditionGroup> groups,
    @JsonInclude(JsonInclude.Include.NON_NULL) String nestedScopeField,
    @JsonIgnore List<String> expectedNestedPaths) {
  public static final int MAX_DEPTH = 4;
  public static final int MAX_FILTERS = 30;

  public enum Logic {
    AND, OR, NESTED_AND, NESTED_OR;

    public boolean nested() { return this == NESTED_AND || this == NESTED_OR; }
    public boolean conjunction() { return this == AND || this == NESTED_AND; }
  }

  public ConditionGroup {
    if (logic == null) throw new IllegalArgumentException("请选择条件组的匹配方式");
    if (logic.nested() ? nestedScopeField == null || nestedScopeField.isBlank() || nestedScopeField.length() > 100
        : nestedScopeField != null) throw new IllegalArgumentException("请选择同元素条件组的嵌套字段");
    expectedNestedPaths = expectedNestedPaths == null ? null : List.copyOf(expectedNestedPaths);
    filters = filters == null ? List.of() : checkedCopy(filters);
    groups = groups == null ? List.of() : checkedCopy(groups);
    if (filters.isEmpty() && groups.isEmpty()) throw new IllegalArgumentException("条件组不能为空");
    int leaves = filters.size();
    int nodes = 1;
    for (ConditionGroup group : groups) {
      Counts counts = count(group, 2);
      leaves += counts.leaves();
      nodes += counts.nodes();
    }
    if (leaves > MAX_FILTERS || nodes > MAX_FILTERS) throw new IllegalArgumentException("条件或条件组超过 30 项");
  }

  public ConditionGroup(Logic logic, List<Filter> filters, List<ConditionGroup> groups) {
    this(logic, filters, groups, null);
  }
  public ConditionGroup(Logic logic, List<Filter> filters, List<ConditionGroup> groups, String nestedScopeField) {
    this(logic, filters, groups, nestedScopeField, null);
  }

  public List<Filter> leaves() {
    List<Filter> result = new ArrayList<>(filters);
    for (ConditionGroup group : groups) result.addAll(group.leaves());
    return List.copyOf(result);
  }

  public ConditionGroup mapFilters(UnaryOperator<Filter> mapper) {
    return mapFields(mapper, UnaryOperator.identity());
  }

  public ConditionGroup mapFields(UnaryOperator<Filter> mapper, UnaryOperator<String> scopeMapper) {
    return new ConditionGroup(logic, filters.stream().map(mapper).toList(),
        groups.stream().map(group -> group.mapFields(mapper, scopeMapper)).toList(),
        nestedScopeField == null ? null : scopeMapper.apply(nestedScopeField), expectedNestedPaths);
  }

  public boolean hasNestedScope() {
    return logic.nested() || groups.stream().anyMatch(ConditionGroup::hasNestedScope);
  }

  public List<String> scopeFields() {
    List<String> result = new ArrayList<>();
    if (nestedScopeField != null) result.add(nestedScopeField);
    for (ConditionGroup child : groups) result.addAll(child.scopeFields());
    return List.copyOf(result);
  }

  private static Counts count(ConditionGroup group, int depth) {
    if (depth > MAX_DEPTH) throw new IllegalArgumentException("条件组最多支持 4 层");
    int leaves = group.filters.size();
    int nodes = 1;
    for (ConditionGroup child : group.groups) {
      Counts counts = count(child, depth + 1);
      leaves += counts.leaves();
      nodes += counts.nodes();
    }
    return new Counts(leaves, nodes);
  }

  private record Counts(int leaves, int nodes) {}

  private static <T> List<T> checkedCopy(List<T> values) {
    if (values.stream().anyMatch(java.util.Objects::isNull)) throw new IllegalArgumentException("条件组不能包含空项");
    return List.copyOf(values);
  }
}
