package com.gmweb.routing;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.routing.RoutingContract.*;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;

/** One logical-to-physical plan used by ad hoc and saved queries. Planning performs no external reads. */
@Service
public class DatasetQueryPlanner {
  public static final long RELATIVE_TIME_VERSION = 2L;
  public static final long NESTED_GROUP_VERSION = 3L;

  public record Prepared(DatasetView dataset, ReadRequest physical, BindingView binding, PreviewPlan summary) {
    /** Scope predicates are resolved from live metadata and can change without a routing version change. */
    public List<Filter> resolvedScope() {
      var columns = binding.scopeColumns();
      if (columns.isEmpty()) return List.of();
      int start = binding.fixedFilters().size();
      int end = start + columns.size();
      List<Filter> predicates = physical.filters();
      if (summary.enforcedConditionCount() != end || predicates.size() < end) {
        throw new IllegalStateException("无法确认查询的物理范围条件");
      }
      List<Filter> scope = predicates.subList(start, end);
      for (int index = 0; index < scope.size(); index++) {
        Filter predicate = scope.get(index);
        if (predicate == null || predicate.operator() != Operator.EQ
            || !columns.get(index).field().equals(predicate.field())
            || !(predicate.value() instanceof String)) {
          throw new IllegalStateException("无法确认查询的物理范围条件");
        }
      }
      return List.copyOf(scope);
    }

    public void requireSameRouteAndScope(Prepared current) {
      requireSame(summary.stamp(), current.summary.stamp());
      if (!resolvedScope().equals(current.resolvedScope())) {
        throw new IllegalStateException("查询执行期间物理范围发生变化，已放弃本次结果");
      }
    }
  }
  private final DatasetAuthorization authorization;
  private final DatasetCatalogService catalog;
  private final DatasetRoutingService routing;
  private final DatasetFieldAccess fields;
  private final ConnectorCatalog connectors;
  public DatasetQueryPlanner(DatasetAuthorization authorization, DatasetCatalogService catalog, DatasetRoutingService routing,
      DatasetFieldAccess fields, ConnectorCatalog connectors) {
    this.authorization = authorization; this.catalog = catalog; this.routing = routing;
    this.fields = fields; this.connectors = connectors;
  }
  public Prepared prepare(long datasetId, PreviewRequest request) {
    return prepare(datasetId, request, Instant.now());
  }

  public Prepared prepare(long datasetId, PreviewRequest request, Instant reference) {
    return prepare(datasetId, request, reference, null);
  }

  public Prepared prepareFrozen(long datasetId, PreviewRequest request, List<RelativeTime.Bounds> windows) {
    return prepare(datasetId, request, null, List.copyOf(windows));
  }

  private Prepared prepare(long datasetId, PreviewRequest request, Instant reference, List<RelativeTime.Bounds> windows) {
    var scoped = authorization.requireForPlan(datasetId, request.context());
    DatasetView dataset = catalog.view(scoped.dataset());
    QuerySafety.validate(new ReadRequest("", dataset.key(), request.fields(), request.filters(), request.sort(), request.limit(),
        null, null, null, null, request.filterGroup()), dataset.fields());
    if (windows != null && request.allFilters().stream().filter(Filter::usesRelativeTime).count() != windows.size())
      throw new IllegalStateException("冻结的时间区间与查询定义不匹配");
    Iterator<RelativeTime.Bounds> frozen = windows == null ? null : windows.iterator();
    var route = routing.resolveForPlan(scoped);
    Resolution resolution = route.resolution();
    if (!"RESOLVED".equals(resolution.status())) throw new IllegalArgumentException("所选范围没有已启用的数据路由");
    BindingView binding = resolution.binding();
    ConnectorType databaseType = route.databaseType();
    boolean searchIndex = databaseType == ConnectorType.ELASTICSEARCH;
    boolean nestedGroup = request.filterGroup() != null && request.filterGroup().hasNestedScope();
    if (nestedGroup && !searchIndex)
      throw new IllegalArgumentException("同元素条件组需要 Elasticsearch 嵌套字段");
    if (request.aggregation() != null) {
      request.aggregation().validate(dataset.fields(), databaseType);
      if (!request.sort().isEmpty()) throw new IllegalArgumentException("聚合按分组字段顺序排列，请清空明细排序");
    }
    if (searchIndex && request.aggregation() == null) fields.requireSearchIndexPreview(datasetId, request);
    else fields.require(datasetId, request);
    Map<String, String> mapping = new LinkedHashMap<>();
    binding.mapping().forEach(item -> mapping.put(item.logical(), item.physical()));
    java.util.function.UnaryOperator<Filter> mapFilter = filter -> {
      Filter mapped = mappedFilter(dataset, mapping, searchIndex, filter);
      if (!mapped.usesRelativeTime()) return mapped;
      return mapped.withTimeBounds(frozen == null ? mapped.relativeTime().resolve(reference) : frozen.next());
    };
    List<Filter> predicates = new ArrayList<>();
    resolution.enforcedFilters().forEach(filter -> predicates.add(
        searchIndex ? filter.requiring(Filter.Requirement.ENFORCED_ROOT) : filter));
    request.filters().forEach(filter -> predicates.add(mapFilter.apply(filter)));
    if (request.allFilters().size() + resolution.enforcedFilters().size() > ConditionGroup.MAX_FILTERS)
      throw new IllegalArgumentException("用户筛选与管理员范围条件合计不能超过 30 项，请减少筛选条件");
    ConditionGroup filterGroup = request.filterGroup() == null ? null : request.filterGroup().mapFields(mapFilter, mapping::get);
    if (nestedGroup) filterGroup = pinNestedGroup(filterGroup, binding);
    ReadRequest physical = new ReadRequest(binding.namespace(), binding.object(), request.fields().stream().map(mapping::get).distinct().toList(),
        predicates, request.sort().stream().map(sort -> new Sort(mapping.get(sort.field()), sort.descending())).toList(),
        request.limit(), mappedAggregation(request.aggregation(), mapping), binding.httpPagination(), binding.httpOffsetPagination(),
        binding.httpCursorPagination(), filterGroup);
    Capability capability = connectors.require(databaseType).capability();
    if ((physical.hasFilters() && !capability.filtering()) || (!request.sort().isEmpty() && !capability.sorting()))
      throw new IllegalArgumentException("当前来源不支持所选筛选或排序；请调整查询或配置支持条件下推的数据源");
    ExecutionStamp stamp = new ExecutionStamp(datasetId, resolution.route().id(), binding.id(), binding.dataSourceId(), resolution.versions());
    if (nestedGroup) stamp = stamp.withQueryDefinitionVersion(NESTED_GROUP_VERSION);
    else if (request.hasRelativeTime()) stamp = stamp.withQueryDefinitionVersion(RELATIVE_TIME_VERSION);
    else if (request.filterGroup() != null || (request.aggregation() != null && !request.aggregation().timeBuckets().isEmpty())
        || (searchIndex && predicates.stream().anyMatch(filter -> filter.requirement() == Filter.Requirement.FILTER_ONLY)))
      stamp = stamp.withQueryDefinitionVersion();
    List<String> notices = new ArrayList<>(List.of("预览仅返回一页；配置版本固定不等于数据快照，实际一致性由执行结果说明。"));
    if (request.hasRelativeTime()) notices.add("相对时间在每次预览或开启游标时解析，导出沿用受理时冻结的时间区间。");
    if (databaseType == ConnectorType.HTTP_JSON) {
      if (binding.httpCursorPagination() != null)
        notices.add("预览仍只返回当前一次响应；该绑定已登记游标分页，连续读取会按服务端返回的游标逐页请求，直到结束标记确认末页。");
      else if (binding.httpOffsetPagination() != null)
        notices.add("预览仍只返回当前一次响应；该绑定已登记 offset 分页，连续读取会按登记窗口推进，直到结束标记确认末页。");
      else if (binding.httpPagination() != null)
        notices.add("预览仍只返回当前一次响应；该绑定已登记页码分页，连续读取会按登记参数逐页请求，直到结束标记确认末页。");
      else
        notices.add("HTTP API 仅展示本次响应，不代表全部分页数据；如需完整读取请先在数据映射中登记分页协议。");
    } else {
      notices.add("数据库支持连续读取，保存查询后可创建完整导出任务。");
    }
    if (request.aggregation() != null) {
      notices.add("指标由数据库基于全部匹配记录计算；分组数量可能超过预览上限，可连续读取。");
      if (!request.aggregation().groups().isEmpty())
        notices.add("分组按所选维度依次升序返回；预览上限按分组行计算。");
      if (searchIndex)
        notices.add("Elasticsearch 非空计数按存在索引值的文档计数；数值指标使用双精度浮点。");
    } else if (request.sort().isEmpty()) notices.add("未指定排序，返回顺序由数据源决定。");
    PreviewPlan summary = new PreviewPlan(datasetId, dataset.name(), databaseType.name(), resolution.route().name(),
        request.context(), request.limit(), 1_000_000, route.timeoutSeconds(), resolution.enforcedFilters().size(),
        "PREVIEW_ONLY", stamp, notices, TimeBucket.support(databaseType));
    return new Prepared(dataset, physical, binding, summary);
  }

  private ConditionGroup pinNestedGroup(ConditionGroup group, BindingView binding) {
    Map<String, List<String>> paths = new HashMap<>();
    binding.mapping().forEach(field -> paths.put(field.physical(), field.nestedPaths()));
    for (String scope : group.scopeFields()) {
      if (paths.getOrDefault(scope, List.of()).isEmpty())
        throw new IllegalArgumentException("当前绑定缺少同元素条件的数组元数据，请从数据源重新登记绑定");
    }
    return NestedConditionScopes.pin(group, name -> paths.getOrDefault(name, List.of()));
  }
  private Filter mappedFilter(DatasetView dataset, Map<String, String> mapping, boolean searchIndex, Filter filter) {
    Filter mapped = filter.mappedTo(mapping.get(filter.field()));
    if (!searchIndex) return mapped;
    Field logical = QuerySafety.field(dataset.fields(), filter.field());
    return mapped.requiring(logical.filterOnly() ? Filter.Requirement.FILTER_ONLY : Filter.Requirement.ROOT);
  }
  private Aggregation mappedAggregation(Aggregation aggregation, Map<String, String> mapping) {
    if (aggregation == null) return null;
    Map<String, TimeBucket> buckets = new LinkedHashMap<>();
    aggregation.timeBuckets().forEach((field, bucket) -> buckets.put(mapping.get(field), bucket));
    return new Aggregation(aggregation.groups().stream().map(mapping::get).toList(), aggregation.metrics().stream()
        .map(metric -> new Aggregation.Metric(metric.operation(), metric.field() == null ? null : mapping.get(metric.field()))).toList(), buckets);
  }
  public static void requireSame(ExecutionStamp expected, ExecutionStamp actual) {
    if (expected != null && !expected.equals(actual))
      throw new IllegalStateException("查询依赖的数据集、路由或连接已变更，请查看执行范围并重新校验保存后运行");
  }
}
