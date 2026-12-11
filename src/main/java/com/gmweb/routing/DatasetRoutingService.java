package com.gmweb.routing;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.DataSource;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.cache.PreviewCacheDependenciesChanged;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.util.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DatasetRoutingService {
  private final DatasetRouteRepository routes;
  private final DatasetCatalogService catalog;
  private final RoutingContextService contexts;
  private final DataConnectionService connections;
  private final RoutingJson json;
  private final AuditService audit;
  private final ApplicationEventPublisher events;
  public DatasetRoutingService(DatasetRouteRepository routes, DatasetCatalogService catalog, RoutingContextService contexts,
      DataConnectionService connections, RoutingJson json, AuditService audit, ApplicationEventPublisher events) {
    this.routes = routes; this.catalog = catalog; this.contexts = contexts;
    this.connections = connections; this.json = json; this.audit = audit;
    this.events = events;
  }
  public List<RouteView> list(long dataset) {
    catalog.require(dataset);
    return configuredRoutes(dataset);
  }
  private List<RouteView> configuredRoutes(long dataset) {
    return routes.findByTenantIdAndDatasetIdOrderByPriorityAsc(TenantContext.require(), dataset).stream().map(this::view).toList();
  }
  @Transactional public RouteView save(Long id, RouteForm form, String actor) {
    Dataset dataset = catalog.require(form.datasetId());
    catalog.lock(dataset.getId());
    contexts.validate(dataset.getGameId(), form.scope());
    DatasetBinding binding = catalog.requireBinding(form.bindingId());
    if (binding.getDatasetId() != dataset.getId() || !binding.isEnabled()) throw new IllegalArgumentException("请选择当前数据集内启用的绑定");
    var connection = connections.require(binding.getDataSourceId());
    if (form.enabled() && !connection.isEnabled()) throw new IllegalArgumentException("不能启用指向禁用连接的路由");
    DatasetRoute route = id == null ? new DatasetRoute() : require(id);
    if (id != null && (route.getVersion() != form.version() || route.getDatasetId() != dataset.getId()))
      throw new IllegalStateException("路由已变更，请刷新");
    if (form.enabled()) for (RouteView other : list(dataset.getId())) {
      if (!other.enabled() || Objects.equals(other.id(), id) || other.priority() != form.priority()) continue;
      if (form.scope().overlaps(other.scope()) && !form.scope().moreSpecificThan(other.scope()) && !other.scope().moreSpecificThan(form.scope()))
        throw new IllegalArgumentException("与路由「" + other.name() + "」存在同优先级范围冲突，请缩小范围或调整优先级");
    }
    route.setTenantId(TenantContext.require()); route.setDatasetId(dataset.getId()); route.setBindingId(binding.getId());
    route.setName(form.name()); route.setScopeJson(json.write(form.scope())); route.setPriority(form.priority()); route.setEnabled(form.enabled());
    DatasetRoute saved = routes.saveAndFlush(route);
    audit.record(actor, "DATASET_ROUTE_SAVED", String.valueOf(saved.getId()), "datasetId=" + dataset.getId() + ",version=" + saved.getVersion());
    events.publishEvent(new PreviewCacheDependenciesChanged(saved.getTenantId()));
    return view(saved);
  }
  @Transactional public void delete(long id, long version, String actor) {
    DatasetRoute route = require(id); catalog.require(route.getDatasetId()); catalog.lock(route.getDatasetId());
    if (route.getVersion() != version) throw new IllegalStateException("路由已变更，请刷新");
    routes.delete(route); audit.record(actor, "DATASET_ROUTE_DELETED", String.valueOf(id), "datasetId=" + route.getDatasetId());
    events.publishEvent(new PreviewCacheDependenciesChanged(route.getTenantId()));
  }
  public Resolution resolve(long datasetId, Context context) {
    return select(catalog.requireScoped(datasetId, context)).resolution();
  }

  public record PlannedRoute(Resolution resolution, ConnectorType databaseType, int timeoutSeconds) {}

  /** Uses the same dataset and scope that passed authorization for the current plan. */
  public PlannedRoute resolveForPlan(DatasetCatalogService.ScopedDataset scoped) {
    var selected = select(scoped);
    if (selected.connection() == null) return new PlannedRoute(selected.resolution(), null, 0);
    var settings = connections.settings(selected.connection());
    return new PlannedRoute(selected.resolution(), settings.databaseType(), settings.timeoutSeconds());
  }

  private record SelectedRoute(Resolution resolution, DataSource connection) {}

  private SelectedRoute select(DatasetCatalogService.ScopedDataset scoped) {
    long datasetId = scoped.dataset().getId();
    long datasetVersion = scoped.dataset().getVersion();
    var resolved = scoped.scope();
    List<Candidate> candidates = new ArrayList<>();
    List<RouteView> matched = new ArrayList<>();
    for (RouteView route : configuredRoutes(datasetId)) {
      boolean matches = route.scope().matches(resolved.selectors());
      candidates.add(new Candidate(route.id(), route.name(), matches, route.enabled(), route.priority(),
          !route.enabled() ? "未启用" : matches ? "范围匹配" : "范围不匹配"));
      if (route.enabled() && matches) matched.add(route);
    }
    if (matched.isEmpty()) {
      var resolution = new Resolution("NO_MATCH", null, null, List.copyOf(candidates), List.of(), Map.of("dataset", datasetVersion));
      return new SelectedRoute(resolution, null);
    }
    int priority = matched.stream().mapToInt(RouteView::priority).min().orElseThrow();
    List<RouteView> winners = matched.stream().filter(route -> route.priority() == priority)
        .filter(route -> matched.stream().noneMatch(other -> other.priority() == priority && other.scope().moreSpecificThan(route.scope()))).toList();
    if (winners.size() != 1) throw new IllegalStateException("路由存在歧义，已阻止读取");
    RouteView selected = winners.get(0);
    BindingView binding = catalog.view(catalog.requireRouteBinding(datasetId, selected.bindingId()));
    if (!binding.enabled()) throw new IllegalStateException("绑定已禁用");
    var connection = connections.require(binding.dataSourceId());
    if (!connection.isEnabled()) throw new IllegalStateException("路由目标连接已禁用");
    List<Filter> enforced = new ArrayList<>(binding.fixedFilters());
    for (ScopeColumn column : binding.scopeColumns()) {
      String value = resolved.values().get(column.value());
      if (value == null) throw new IllegalArgumentException("该共享数据绑定要求选择范围: " + column.value());
      enforced.add(new Filter(column.field(), Operator.EQ, value));
    }
    var resolution = new Resolution("RESOLVED", selected, binding, List.copyOf(candidates), List.copyOf(enforced),
        Map.of("dataset", datasetVersion, "route", selected.version(), "binding", binding.version(), "connection", connection.getConfigVersion()));
    return new SelectedRoute(resolution, connection);
  }
  private DatasetRoute require(long id) {
    return routes.findByTenantIdAndId(TenantContext.require(), id).orElseThrow(() -> new IllegalArgumentException("路由不存在"));
  }
  private RouteView view(DatasetRoute route) {
    return new RouteView(route.getId(), route.getDatasetId(), route.getBindingId(), route.getName(), json.read(route.getScopeJson(), ScopePolicy.class),
        route.getPriority(), route.isEnabled(), route.getVersion());
  }
}
