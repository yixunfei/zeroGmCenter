package com.gmweb.routing;

import static com.gmweb.routing.DatasetMetadataContract.*;
import static com.gmweb.service.FieldPolicyService.Action.*;

import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import com.gmweb.service.FieldPolicyService;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DatasetMetadataService {
  private static final Documentation EMPTY = new Documentation(null, Map.of());
  private static final Set<ValueType> NON_SCALAR = Set.of(ValueType.OBJECT, ValueType.ARRAY, ValueType.UNKNOWN);
  private final DatasetCatalogService datasets;
  private final DatasetAuthorization authorization;
  private final DatasetRoutingService routing;
  private final DataAccessService connections;
  private final ConnectorCatalog connectors;
  private final FieldPolicyService policies;
  private final RoutingJson json;
  private final JdbcTemplate jdbc;
  private final AuditService audit;

  public DatasetMetadataService(DatasetCatalogService datasets, DatasetAuthorization authorization,
      DatasetRoutingService routing, DataAccessService connections, ConnectorCatalog connectors,
      FieldPolicyService policies, RoutingJson json, JdbcTemplate jdbc, AuditService audit) {
    this.datasets = datasets;
    this.authorization = authorization;
    this.routing = routing;
    this.connections = connections;
    this.connectors = connectors;
    this.policies = policies;
    this.json = json;
    this.jdbc = jdbc;
    this.audit = audit;
  }

  EditView editable(long id) {
    datasets.require(id);
    return document(id, false);
  }

  @Transactional
  EditView save(long id, Update update, String actor) {
    datasets.require(id);
    var dataset = datasets.lock(id);
    var current = document(id, true);
    if (current.version() != update.version())
      throw new IllegalStateException("数据集元信息已变更，请加载最新版本");

    var normalized = normalize(update.documentation(), datasets.view(dataset).fields());
    if (current.documentation().equals(normalized)) return current;
    String body = json.write(normalized);
    if (body.getBytes(StandardCharsets.UTF_8).length > 32_000)
      throw new IllegalArgumentException("数据集元信息超过 32 KB，请缩短字段说明");
    long version = current.version() + 1;
    long tenant = TenantContext.require();
    if (current.version() == 0) {
      jdbc.update("INSERT INTO dataset_documentation(dataset_id,tenant_id,document_json,version) VALUES(?,?,?,?)",
          id, tenant, body, version);
    } else {
      int updated = jdbc.update("""
          UPDATE dataset_documentation SET document_json=?, version=?
          WHERE dataset_id=? AND tenant_id=? AND version=?
          """, body, version, id, tenant, current.version());
      if (updated != 1) throw new IllegalStateException("数据集元信息已变更，请加载最新版本");
    }
    audit.record(actor, "DATASET_DOCUMENTATION_SAVED", String.valueOf(id),
        "version=" + version + ",documentedFields=" + normalized.fields().size());
    return new EditView(version, normalized);
  }

  ReadView readable(long id, Context context) {
    authorization.require(id, context);
    var dataset = datasets.view(datasets.require(id));
    var documentation = document(id, false).documentation();
    Source source = source(id, context);
    var visible = new ArrayList<FieldView>();
    for (Field field : dataset.fields()) {
      var facts = visibleField(id, field, documentation.fields().get(field.name()), source);
      if (facts != null) visible.add(facts);
    }
    return new ReadView(documentation.description(), source.type(), source.aggregate(),
        source.aggregate() && source.type() != ConnectorType.ELASTICSEARCH, List.copyOf(visible));
  }

  private EditView document(long id, boolean lock) {
    String sql = "SELECT version,document_json FROM dataset_documentation WHERE dataset_id=? AND tenant_id=?";
    return jdbc.query(sql + (lock ? " FOR UPDATE" : ""), (row, number) -> new EditView(row.getLong("version"),
        json.read(row.getString("document_json"), Documentation.class)), id, TenantContext.require())
        .stream().findFirst().orElseGet(() -> new EditView(0, EMPTY));
  }

  private FieldView visibleField(long id, Field field, FieldNote note, Source source) {
    String resource = "dataset:" + id;
    var view = policies.decide(resource, field.name(), VIEW);
    if (!field.filterOnly() && !view.allowed()) return null;
    boolean search = policies.decide(resource, field.name(), SEARCH).allowed();
    if (field.filterOnly() && !search) return null;
    boolean selectable = !field.filterOnly();
    boolean scalar = !NON_SCALAR.contains(field.type());
    boolean masked = selectable && view.masked();
    return new FieldView(field.name(), field.type(), field.nativeType(), field.nullable(),
        note == null ? null : note.label(), note == null ? null : note.description(), selectable, masked,
        scalar && search && source.filtering(), selectable && scalar && search && source.sorting(),
        selectable && scalar && search && !masked && source.aggregate() && !field.name().startsWith("__gm_metric_"),
        selectable && source.fullRead() && policies.decide(resource, field.name(), EXPORT).allowed());
  }

  private Source source(long id, Context context) {
    try {
      var resolved = routing.resolve(id, context);
      if (resolved.binding() == null) return Source.UNAVAILABLE;
      var binding = resolved.binding();
      ConnectorType type = connections.type(binding.dataSourceId());
      var capability = connectors.require(type).capability();
      boolean database = type != ConnectorType.HTTP_JSON;
      boolean fullRead = database || binding.httpPagination() != null || binding.httpOffsetPagination() != null
          || binding.httpCursorPagination() != null;
      return new Source(type, capability.filtering(), capability.sorting(), database, fullRead);
    } catch (IllegalArgumentException | IllegalStateException unavailable) {
      return Source.UNAVAILABLE;
    }
  }

  private static Documentation normalize(Documentation document, List<Field> fields) {
    Map<String, FieldNote> notes = new LinkedHashMap<>();
    var names = fields.stream().map(Field::name).collect(java.util.stream.Collectors.toSet());
    for (var entry : document.fields().entrySet()) {
      if (!names.contains(entry.getKey())) throw new IllegalArgumentException("元信息包含未登记字段");
      var note = entry.getValue();
      String label = text(note.label(), false);
      String description = text(note.description(), true);
      if (label != null || description != null) notes.put(entry.getKey(), new FieldNote(label, description));
    }
    return new Documentation(text(document.description(), true), notes);
  }

  private static String text(String value, boolean multiline) {
    if (value == null || value.isBlank()) return null;
    if (value.codePoints().anyMatch(c -> Character.isISOControl(c) && !(multiline && (c == '\n' || c == '\r' || c == '\t'))))
      throw new IllegalArgumentException("元信息文字包含无效的控制字符");
    return value.strip();
  }

  private record Source(ConnectorType type, boolean filtering, boolean sorting, boolean aggregate, boolean fullRead) {
    private static final Source UNAVAILABLE = new Source(null, false, false, false, false);
  }
}
