package com.gmweb.datasource;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** Binds each same-element group to an ancestor in a registered source mapping. */
public final class NestedConditionScopes {
  private NestedConditionScopes() {}

  public static ConditionGroup pin(ConditionGroup group, Function<String, List<String>> paths) {
    return pin(group, paths, List.of());
  }

  private static ConditionGroup pin(ConditionGroup group, Function<String, List<String>> paths, List<String> parent) {
    List<String> scope = scope(group, paths, parent);
    for (var filter : group.filters()) requireFieldScope(paths.apply(filter.field()), scope);
    var groups = group.groups().stream().map(child -> pin(child, paths, scope)).toList();
    return new ConditionGroup(group.logic(), group.filters(), groups, group.nestedScopeField(), group.logic().nested() ? scope : null);
  }

  public static List<String> scope(ConditionGroup group, Function<String, List<String>> paths, List<String> parent) {
    if (!group.logic().nested()) return parent;
    List<String> scope = paths.apply(group.nestedScopeField());
    if (group.expectedNestedPaths() != null && !group.expectedNestedPaths().equals(scope))
      throw new IllegalArgumentException("同元素条件组的数组映射已变化，请重新校验数据绑定");
    if (scope.isEmpty()) throw new IllegalArgumentException("同元素条件组需要选择嵌套数组字段");
    if (scope.size() <= parent.size() || !scope.subList(0, parent.size()).equals(parent))
      throw new IllegalArgumentException("同元素子条件组须选择当前数组内的更深一层数组");
    return scope;
  }

  public static void requireFieldScope(List<String> field, List<String> scope) {
    if (!Objects.equals(field, scope))
      throw new IllegalArgumentException("条件的字段须位于当前层。更深的数组请使用同元素子条件组");
  }
}
