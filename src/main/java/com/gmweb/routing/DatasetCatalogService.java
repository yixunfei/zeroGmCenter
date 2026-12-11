package com.gmweb.routing;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.cache.PreviewCacheDependenciesChanged;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.util.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class DatasetCatalogService {
  private final DatasetRepository datasets;
  private final DatasetBindingRepository bindings;
  private final DatasetRouteRepository routes;
  private final RoutingContextService scopes;
  private final RoutingJson json;
  private final DataAccessService access;
  private final AuditService audit;
  private final TransactionTemplate transaction;
  private final ApplicationEventPublisher events;
  public DatasetCatalogService(DatasetRepository datasets, DatasetBindingRepository bindings, DatasetRouteRepository routes,
      RoutingContextService scopes, RoutingJson json, DataAccessService access, AuditService audit,
      TransactionTemplate transaction, ApplicationEventPublisher events) {
    this.datasets = datasets; this.bindings = bindings; this.routes = routes; this.scopes = scopes;
    this.json = json; this.access = access; this.audit = audit; this.transaction = transaction;
    this.events = events;
  }
  public List<DatasetView> list(long game) {
    scopes.game(game);
    return datasets.findByTenantIdAndGameIdOrderByIdAsc(TenantContext.require(), game).stream().map(this::view).toList();
  }
  public DatasetView create(DatasetForm form, String actor) {
    scopes.game(form.gameId());
    validateDatasetForm(form);
    return transaction.execute(status -> {
      if (datasets.existsByTenantIdAndGameIdAndKey(TenantContext.require(), form.gameId(), form.key()))
        throw new IllegalArgumentException("该游戏内已存在同名数据集标识");
      Dataset dataset = new Dataset();
      dataset.setTenantId(TenantContext.require()); dataset.setGameId(form.gameId()); dataset.setKey(form.key());
      dataset.setName(form.name()); dataset.setFieldsJson(json.write(form.fields()));
      Dataset saved = datasets.saveAndFlush(dataset);
      audit.record(actor, "DATASET_CREATED", String.valueOf(saved.getId()), "gameId=" + form.gameId());
      events.publishEvent(new PreviewCacheDependenciesChanged(saved.getTenantId()));
      return view(saved);
    });
  }
  public List<BindingView> bindings(long dataset) {
    require(dataset);
    return bindings.findByTenantIdAndDatasetIdOrderByIdAsc(TenantContext.require(), dataset).stream().map(this::view).toList();
  }
  public BindingView saveBinding(Long id, BindingForm form, String actor) {
    return saveBindingWithMetadata(id, form, actor, null);
  }

  /**
   * H03 submit entry (D06 §6.5 step 8): the OpenAPI import chain reads connection metadata
   * exactly once outside this method, so it passes the already fetched {@code metadata} list
   * in and a second remote read is forbidden. The regular {@link #saveBinding} path passes
   * {@code null} and performs its own metadata read; locking, version checks, route-reference
   * restrictions, the transaction and the audit entry are identical for both callers.
   */
  public BindingView saveBindingWithMetadata(Long id, BindingForm form, String actor,
                                             List<Field> preloadedMetadata) {
    Dataset dataset = require(form.datasetId());
    // C1 (mutual exclusion) is checked before any connection metadata read, so a mixed
    // registration fails with zero remote involvement.
    int registered = countProtocols(form.httpPagination(), form.httpOffsetPagination(), form.httpCursorPagination());
    if (registered > 1)
      throw new IllegalArgumentException("同一绑定只能登记一种分页协议（页码、offset 或游标分页），不能同时登记");
    if (registered > 0 && access.type(form.dataSourceId()) != ConnectorType.HTTP_JSON)
      throw new IllegalArgumentException("仅 HTTP_JSON 连接的绑定可以登记完整分页协议");
    List<Field> metadata = preloadedMetadata != null ? preloadedMetadata
        : access.fields(form.dataSourceId(), form.namespace(), form.object());
    validateMappingCore(dataset, form, metadata);
    BindingForm definition = withVerifiedPaths(form, metadata);
    return transaction.execute(status -> {
      lock(dataset.getId());
      DatasetBinding binding = id == null ? new DatasetBinding() : requireBinding(id);
      if (id != null && (binding.getVersion() != form.version() || binding.getDatasetId() != form.datasetId()))
        throw new IllegalStateException("绑定已变更或不属于该数据集");
      if (id != null && routes.existsByTenantIdAndBindingId(TenantContext.require(), id)
          && !isPaginationOnlyChange(binding, definition))
        throw new IllegalArgumentException("该绑定已有路由引用，映射与范围请复制为新绑定并显式切换路由；仅分页登记可在此直接修改");
      binding.setTenantId(TenantContext.require()); binding.setDatasetId(form.datasetId()); binding.setDataSourceId(form.dataSourceId());
      binding.setName(form.name()); binding.setDefinitionJson(json.write(definition)); binding.setEnabled(form.enabled());
      DatasetBinding saved = bindings.saveAndFlush(binding);
      audit.record(actor, "DATASET_BINDING_SAVED", String.valueOf(saved.getId()), "datasetId=" + dataset.getId());
      events.publishEvent(new PreviewCacheDependenciesChanged(saved.getTenantId()));
      return view(saved);
    });
  }

  private BindingForm withVerifiedPaths(BindingForm form, List<Field> metadata) {
    List<FieldMapping> verified = form.mapping().stream().map(item -> new FieldMapping(item.logical(), item.physical(),
        QuerySafety.field(metadata, item.physical()).nestedPaths())).toList();
    return new BindingForm(form.datasetId(), form.dataSourceId(), form.name(), form.namespace(), form.object(),
        verified, form.fixedFilters(), form.scopeColumns(), form.distribution(), form.enabled(), form.version(),
        form.httpPagination(), form.httpOffsetPagination(), form.httpCursorPagination());
  }
  /**
   * A binding referenced by routes may still register, adjust or remove its HTTP pagination
   * registration: every other field must match the stored definition exactly, so routes keep
   * serving the same physical contract and nothing is silently overwritten; the version bump
   * invalidates old execution stamps either way. Any other difference falls back to the
   * copy-as-new-binding rule.
   *
   * <p>The three pagination registration fields are compared as one group: a page ↔ offset ↔
   * cursor ↔ removal transition is allowed on a referenced binding, while an unchanged
   * pagination definition is still a duplicate binding update and must be rejected.
   */
  private boolean isPaginationOnlyChange(DatasetBinding binding, BindingForm form) {
    BindingForm stored = json.read(binding.getDefinitionJson(), BindingForm.class);
    return binding.getDatasetId() == form.datasetId()
        && binding.getDataSourceId() == form.dataSourceId()
        && Objects.equals(binding.getName(), form.name())
        && binding.isEnabled() == form.enabled()
        && Objects.equals(stored.namespace(), form.namespace())
        && Objects.equals(stored.object(), form.object())
        && Objects.equals(stored.mapping(), form.mapping())
        && Objects.equals(stored.fixedFilters(), form.fixedFilters())
        && Objects.equals(stored.scopeColumns(), form.scopeColumns())
        && stored.distribution() == form.distribution()
        && paginationChanged(stored, form);
  }

  private boolean paginationChanged(BindingForm stored, BindingForm form) {
    return !Objects.equals(stored.httpPagination(), form.httpPagination())
        || !Objects.equals(stored.httpOffsetPagination(), form.httpOffsetPagination())
        || !Objects.equals(stored.httpCursorPagination(), form.httpCursorPagination());
  }
  /**
   * Dataset field rules shared with {@code create} (D06 §4.3). Callers that create a dataset
   * must still invoke {@code RoutingContextService.game} themselves before this check.
   */
  public void validateDatasetForm(DatasetForm form) {
    if (form.fields() == null || form.fields().isEmpty() || form.fields().size() > 100) throw new IllegalArgumentException("请选择 1–100 个字段");
    if (form.fields().stream().allMatch(Field::filterOnly)) throw new IllegalArgumentException("至少选择一个结果字段");
    Set<String> names = new HashSet<>();
    for (Field field : form.fields()) {
      if (field.name() == null || !field.name().matches("[a-zA-Z_][a-zA-Z0-9_.-]{0,99}") || field.type() == null || !names.add(field.name()))
        throw new IllegalArgumentException("字段名必须有效且唯一");
    }
  }

  /** Mapping rules shared with {@code saveBinding}; does not open a transaction or read metadata. */
  public void validateMappingCore(Dataset dataset, BindingForm form, List<Field> metadata) {
    validateMappingCore(json.fields(dataset.getFieldsJson()), form, metadata);
  }

  /** Same rules when the dataset row does not exist yet (CREATE_NEW, before the business transaction). */
  public void validateMappingCore(List<Field> logical, BindingForm form, List<Field> metadata) {
    if (form.distribution() == null) throw new IllegalArgumentException("请明确选择数据独占或共享方式");
    if (form.distribution() == Distribution.SHARED_OBJECT && form.scopeColumns().stream().noneMatch(column -> column.value() == ScopeValue.GAME_KEY))
      throw new IllegalArgumentException("共享数据对象必须配置游戏范围字段");
    if (form.mapping().size() != logical.size()) throw new IllegalArgumentException("请映射所有数据集字段");
    Set<String> names = new HashSet<>();
    Set<String> projection = new LinkedHashSet<>();
    for (FieldMapping mapping : form.mapping()) {
      if (!names.add(mapping.logical())) throw new IllegalArgumentException("逻辑字段不能重复映射");
      Field target = QuerySafety.field(logical, mapping.logical()), source = QuerySafety.field(metadata, mapping.physical());
      if (target.type() != source.type()) throw new IllegalArgumentException("字段 " + target.name() + " 的类型不一致");
      if (target.filterOnly() != source.filterOnly()) throw new IllegalArgumentException("字段 " + target.name() + " 的筛选用途不一致");
      if (!source.filterOnly()) projection.add(source.name());
    }
    Set<ScopeValue> values = new HashSet<>();
    for (ScopeColumn column : form.scopeColumns()) {
      QuerySafety.requireProjectable(QuerySafety.field(metadata, column.field()));
      if (!values.add(column.value())) throw new IllegalArgumentException("范围字段不能重复");
    }
    if (form.fixedFilters().stream().anyMatch(Filter::usesRelativeTime))
      throw new IllegalArgumentException("数据绑定的固定条件需要固定值，相对时间可在查询中配置");
    var fixed = form.fixedFilters().stream().map(filter -> filter.requiring(Filter.Requirement.ROOT)).toList();
    QuerySafety.validate(new ReadRequest(form.namespace(), form.object(), List.copyOf(projection), fixed, List.of(), 1), metadata);
  }
  public Dataset require(long id) {
    Dataset dataset = registered(id);
    scopes.game(dataset.getGameId()); return dataset;
  }
  public record ScopedDataset(Dataset dataset, RoutingContextService.Resolved scope) {}

  ScopedDataset requireScoped(long id, Context context) {
    Dataset dataset = registered(id);
    return new ScopedDataset(dataset, scopes.resolve(dataset.getGameId(), context));
  }

  private Dataset registered(long id) {
    return datasets.findByTenantIdAndId(TenantContext.require(), id)
        .orElseThrow(() -> new IllegalArgumentException("数据集不存在"));
  }
  public Dataset lock(long id) {
    return datasets.lock(TenantContext.require(), id).orElseThrow(() -> new IllegalArgumentException("数据集不存在"));
  }
  public DatasetBinding requireBinding(long id) {
    DatasetBinding binding = bindings.findByTenantIdAndId(TenantContext.require(), id).orElseThrow(() -> new IllegalArgumentException("绑定不存在"));
    require(binding.getDatasetId()); return binding;
  }
  DatasetBinding requireRouteBinding(long datasetId, long id) {
    return bindings.findByTenantIdAndId(TenantContext.require(), id)
        .filter(binding -> binding.getDatasetId() == datasetId)
        .orElseThrow(() -> new IllegalArgumentException("绑定不存在"));
  }
  public DatasetView view(Dataset dataset) {
    return new DatasetView(dataset.getId(), dataset.getGameId(), dataset.getKey(), dataset.getName(), json.fields(dataset.getFieldsJson()), dataset.getVersion());
  }
  public BindingView view(DatasetBinding binding) {
    BindingForm form = json.read(binding.getDefinitionJson(), BindingForm.class);
    return new BindingView(binding.getId(), binding.getDatasetId(), binding.getDataSourceId(), binding.getName(), form.namespace(), form.object(),
        form.mapping(), form.fixedFilters(), form.scopeColumns(), form.distribution(), binding.isEnabled(), binding.getVersion(),
        form.httpPagination(), form.httpOffsetPagination(), form.httpCursorPagination());
  }

  private static int countProtocols(Object... protocols) {
    int present = 0;
    for (Object protocol : protocols) if (protocol != null) present++;
    return present;
  }
}
