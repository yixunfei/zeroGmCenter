package com.gmweb.datasource;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.model.DataSource;
import com.gmweb.routing.DatasetBindingRepository;
import com.gmweb.routing.DatasetRepository;
import com.gmweb.routing.RoutingContract.BindingForm;
import com.gmweb.routing.RoutingContract.ScopeColumn;
import com.gmweb.routing.RoutingContract.FieldMapping;
import com.gmweb.routing.RoutingJson;
import com.gmweb.routing.Dataset;
import com.gmweb.routing.DatasetBinding;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * On-demand metadata sync check for a connection: compares each enabled dataset binding against
 * the live source fields. Never runs during list refresh — the caller must ask for it explicitly.
 */
@Service
public class ConnectionMetadataService {
  private final DataConnectionService connections;
  private final DatasetBindingRepository bindings;
  private final DatasetRepository datasets;
  private final RoutingJson json;
  public ConnectionMetadataService(DataConnectionService connections, DatasetBindingRepository bindings,
      DatasetRepository datasets, RoutingJson json) {
    this.connections = connections; this.bindings = bindings; this.datasets = datasets; this.json = json;
  }

  public MetadataDiffResult.View diff(long id) {
    DataSource source = connections.require(id);
    List<DatasetBinding> attached = bindings.findByTenantIdAndDataSourceIdOrderByIdAsc(source.getTenantId(), id);
    if (attached.isEmpty()) return MetadataDiffResult.View.empty();
    List<MetadataDiffResult.BindingDiff> rows = new ArrayList<>();
    try (ConnectorSessions.Lease lease = connections.lease(id)) {
      for (DatasetBinding binding : attached) {
        if (!binding.isEnabled()) continue;
        rows.add(diffBinding(lease, source, binding));
      }
    } catch (IllegalArgumentException | IllegalStateException unavailable) {
      // The lease itself failed: every enabled binding reports the same real reason.
      for (DatasetBinding binding : attached) {
        if (!binding.isEnabled()) continue;
        BindingForm form = json.read(binding.getDefinitionJson(), BindingForm.class);
        rows.add(unavailable(source, binding, form));
      }
      return new MetadataDiffResult.View(List.copyOf(rows));
    }
    return new MetadataDiffResult.View(List.copyOf(rows));
  }

  private MetadataDiffResult.BindingDiff diffBinding(ConnectorSessions.Lease lease, DataSource source, DatasetBinding binding) {
    BindingForm form = json.read(binding.getDefinitionJson(), BindingForm.class);
    Dataset dataset = datasets.findByTenantIdAndId(source.getTenantId(), binding.getDatasetId()).orElse(null);
    List<Field> datasetFields = dataset == null ? List.of() : json.fields(dataset.getFieldsJson());
    List<Field> liveFields;
    try {
      liveFields = lease.session().fields(form.namespace(), form.object());
    } catch (Exception e) {
      return unavailable(source, binding, form);
    }
    List<String> referenced = new ArrayList<>();
    for (ScopeColumn column : form.scopeColumns()) referenced.add(column.field());
    for (var filter : form.fixedFilters()) referenced.add(filter.field());
    return MetadataDiffResult.diff(binding.getId(), binding.getName(),
        dataset == null ? "（数据集已删除）" : dataset.getName(), form.namespace(), form.object(),
        datasetFields, form.mapping(), referenced, liveFields);
  }

  private MetadataDiffResult.BindingDiff unavailable(DataSource source, DatasetBinding binding, BindingForm form) {
    return new MetadataDiffResult.BindingDiff(binding.getId(), binding.getName(),
        datasets.findByTenantIdAndId(source.getTenantId(), binding.getDatasetId()).map(Dataset::getName).orElse("（数据集已删除）"),
        form.namespace(), form.object(), MetadataDiffResult.SOURCE_UNAVAILABLE,
        "无法读取当前源字段，请先验证连接可用性", List.of());
  }
}
