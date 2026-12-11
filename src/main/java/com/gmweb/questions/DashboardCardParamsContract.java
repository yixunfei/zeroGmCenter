package com.gmweb.questions;

import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.questions.DashboardContract.CardParams;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.util.*;

/**
 * Parameter mapping for a dashboard card. A card never redefines the pinned query: it may only
 * override values of filters the query already declares, and scope keys the query's own context
 * already carries. Unknown keys are rejected rather than dropped, because a silent no-op would let
 * an editor believe a card is filtered by a field the query does not use. The merged request is
 * re-authorized end to end at run time, so overrides narrow but never widen access.
 */
public final class DashboardCardParamsContract {
  private DashboardCardParamsContract() {}

  private static final Set<String> CONTEXT_KEYS = Set.of("environmentId", "regionKey", "channelKey", "zoneId");

  public static void validate(PreviewRequest definition, CardParams params) {
    if (params == null) return;
    if (params.filters() != null) {
      Set<String> declared = new HashSet<>();
      for (Filter filter : definition.allFilters()) if (!filter.usesRelativeTime()) declared.add(filter.field());
      for (String key : params.filters().keySet())
        if (!declared.contains(key)) throw new IllegalArgumentException("卡片参数引用了查询中不存在的过滤条件：" + key);
    }
    if (params.context() != null) {
      for (String key : params.context().keySet())
        if (!CONTEXT_KEYS.contains(key)) throw new IllegalArgumentException("卡片参数引用了未知的范围字段：" + key);
    }
  }

  /** Merges validated overrides into the pinned definition; returns the definition untouched when nothing is overridden. */
  public static PreviewRequest merge(PreviewRequest definition, CardParams params) {
    if (params == null) return definition;
    Map<String, Object> filters = params.filters(), context = params.context();
    boolean noFilters = filters == null || filters.isEmpty(), noContext = context == null || context.isEmpty();
    if (noFilters && noContext) return definition;
    List<Filter> mergedFilters = new ArrayList<>(definition.filters().size());
    java.util.function.UnaryOperator<Filter> override = filter -> !filter.usesRelativeTime() && filters != null
        && filters.containsKey(filter.field()) ? filter.withValue(filters.get(filter.field())) : filter;
    for (Filter filter : definition.filters()) mergedFilters.add(override.apply(filter));
    return new PreviewRequest(mergeContext(definition.context(), context), definition.fields(), mergedFilters,
        definition.sort(), definition.limit(), definition.aggregation(),
        definition.filterGroup() == null ? null : definition.filterGroup().mapFilters(override));
  }

  private static Context mergeContext(Context context, Map<String, Object> overrides) {
    if (overrides == null || overrides.isEmpty()) return context;
    return new Context(overrides.containsKey("environmentId") ? asLong(overrides.get("environmentId")) : context.environmentId(),
        overrides.containsKey("regionKey") ? String.valueOf(overrides.get("regionKey")) : context.regionKey(),
        overrides.containsKey("channelKey") ? String.valueOf(overrides.get("channelKey")) : context.channelKey(),
        overrides.containsKey("zoneId") ? asLong(overrides.get("zoneId")) : context.zoneId());
  }

  private static Long asLong(Object value) {
    if (value == null) return null;
    if (value instanceof Number number) return number.longValue();
    throw new IllegalArgumentException("范围字段需要数值类型");
  }
}
