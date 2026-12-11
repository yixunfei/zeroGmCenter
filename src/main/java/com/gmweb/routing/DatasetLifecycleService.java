package com.gmweb.routing;

import com.gmweb.routing.cache.PreviewCacheDependenciesChanged;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Deletes only unreferenced configuration, keeping cleanup explicit and reviewable. */
@Service
public class DatasetLifecycleService {
  private final DatasetCatalogService catalog;
  private final DatasetRepository datasets;
  private final DatasetBindingRepository bindings;
  private final DatasetRouteRepository routes;
  private final DatasetGrantRepository grants;
  private final AuditService audit;
  private final com.gmweb.questions.DatasetQuestionRepository questions;
  private final ApplicationEventPublisher events;

  public DatasetLifecycleService(DatasetCatalogService catalog, DatasetRepository datasets,
      DatasetBindingRepository bindings, DatasetRouteRepository routes, DatasetGrantRepository grants, AuditService audit,
      com.gmweb.questions.DatasetQuestionRepository questions, ApplicationEventPublisher events) {
    this.catalog = catalog; this.datasets = datasets; this.bindings = bindings;
    this.routes = routes; this.grants = grants; this.audit = audit;
    this.questions = questions;
    this.events = events;
  }

  @Transactional
  public void deleteBinding(long id, long version, String actor) {
    DatasetBinding binding = catalog.requireBinding(id);
    catalog.lock(binding.getDatasetId());
    if (binding.getVersion() != version) throw new IllegalStateException("绑定已变更，请刷新后重试");
    if (routes.existsByTenantIdAndBindingId(TenantContext.require(), id))
      throw new IllegalArgumentException("此映射仍有路由引用，请先切换或删除对应路由");
    bindings.delete(binding);
    audit.record(actor, "DATASET_BINDING_DELETED", String.valueOf(id), "datasetId=" + binding.getDatasetId());
    events.publishEvent(new PreviewCacheDependenciesChanged(binding.getTenantId()));
  }

  @Transactional
  public void deleteDataset(long id, long version, String actor) {
    catalog.require(id);
    Dataset dataset = catalog.lock(id);
    if (dataset.getVersion() != version) throw new IllegalStateException("数据集已变更，请刷新后重试");
    long tenant = TenantContext.require();
    if (questions.existsByTenantIdAndDatasetId(tenant, id))
      throw new IllegalArgumentException("该数据集仍被保存的查询引用，请先移除相关查询");
    if (!bindings.findByTenantIdAndDatasetIdOrderByIdAsc(tenant, id).isEmpty()
        || !routes.findByTenantIdAndDatasetIdOrderByPriorityAsc(tenant, id).isEmpty()
        || !grants.findByTenantIdAndDatasetId(tenant, id).isEmpty())
      throw new IllegalArgumentException("请先移除该数据集的路由、映射与授权，再删除空数据集");
    datasets.delete(dataset);
    audit.record(actor, "DATASET_DELETED", String.valueOf(id), "gameId=" + dataset.getGameId());
    events.publishEvent(new PreviewCacheDependenciesChanged(tenant));
  }
}
