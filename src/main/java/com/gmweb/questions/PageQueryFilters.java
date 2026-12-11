package com.gmweb.questions;

import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.util.Collection;
import java.util.Set;

/** Page parameters replace values of unambiguous scalar predicates in the top-level conjunction. */
public final class PageQueryFilters {
  public static final int MAX_BINDINGS = 10;
  private static final Set<Operator> SCALAR = Set.of(Operator.EQ, Operator.NE, Operator.GT, Operator.GTE, Operator.LT, Operator.LTE);

  private PageQueryFilters() {}

  public static void requireBindable(PreviewRequest definition, Collection<String> keys) {
    if (keys.isEmpty()) return;
    if (keys.size() > MAX_BINDINGS) throw new IllegalArgumentException("页面查询最多绑定 10 个参数");
    for (String key : keys) {
      if (!bindable(definition, key))
        throw new IllegalArgumentException("页面参数需要绑定唯一的顶层标量查询条件（" + key + "）");
    }
  }

  static boolean bindable(PreviewRequest definition, String key) {
    return definition.filters().stream().anyMatch(filter -> key.equals(filter.field()) && SCALAR.contains(filter.operator()))
        && definition.allFilters().stream().filter(filter -> key.equals(filter.field())).count() == 1;
  }
}
