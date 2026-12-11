package com.gmweb.datasource;

import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.DataSource;
import com.gmweb.queryexecution.ExecutionPermits;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class DataAccessService {
  private final DataConnectionService connections;
  private final DataSourceRepository sources;
  private final ConnectionCheckRepository checks;
  private final AuditService audit;
  private final ConnectorCatalog catalog;
  private final ExecutionPermits permits;
  public DataAccessService(DataConnectionService connections, DataSourceRepository sources, ConnectionCheckRepository checks,
      AuditService audit, ConnectorCatalog catalog, ExecutionPermits permits) {
    this.connections = connections; this.sources = sources; this.checks = checks; this.audit = audit;
    this.catalog = catalog;
    this.permits = permits;
  }
  public Probe test(long id, String actor) {
    DataSource source = connections.require(id);
    if (!source.isEnabled()) throw new IllegalArgumentException("连接已禁用，请启用后测试");
    long started = System.nanoTime();
    Probe result;
    try (var lease = connections.lease(id)) { result = lease.session().probe(); }
    catch (Exception e) { result = new Probe(false, new ConnectionFailure().getMessage(), "", false, (System.nanoTime() - started) / 1_000_000, "ENDPOINT"); }
    ConnectionCheck check = new ConnectionCheck();
    check.setTenantId(TenantContext.require()); check.setDataSourceId(id); check.setConfigVersion(source.getConfigVersion());
    check.setSuccess(result.success()); check.setMessage(result.message()); check.setLatencyMs(result.latencyMs());
    check.setVerification(result.verification());
    checks.save(check);
    checks.trimToRetention(TenantContext.require(), id);
    Boolean healthy = "CONFIGURATION_ONLY".equals(result.verification()) ? null : Boolean.valueOf(result.success());
    sources.updateManagedHealth(TenantContext.require(), id, source.getConfigVersion(), Instant.now(), healthy, result.success() ? null : result.message());
    audit.record(actor, "DATA_CONNECTION_CHECKED", String.valueOf(id), "success=" + result.success() + ",latencyMs=" + result.latencyMs());
    return result;
  }
  public List<ConnectionCheck> history(long id) {
    connections.require(id);
    return checks.findTop20ByTenantIdAndDataSourceIdOrderByIdDesc(TenantContext.require(), id);
  }
  public List<DataObject> objects(long id) {
    try (var lease = connections.lease(id)) { return lease.session().objects(); }
    catch (Exception e) { throw new ConnectionFailure(); }
  }
  public List<Field> fields(long id, String namespace, String object) {
    try (var lease = connections.lease(id)) { return lease.session().fields(namespace, object); }
    catch (Exception e) { throw new ConnectionFailure(); }
  }
  /** Connector type of the registered connection, for capability checks without opening a session. */
  public ConnectorType type(long id) {
    return connections.settings(connections.require(id)).databaseType();
  }
  public ReadResult read(long id, ReadRequest request, String actor) {
    long started = System.nanoTime();
    Instant reference = Instant.now();
    DataSource source = connections.require(id);
    Capability capability = catalog.require(connections.settings(source).databaseType()).capability();
    if ((request.hasFilters() && !capability.filtering()) || (!request.sort().isEmpty() && !capability.sorting()))
      throw new IllegalArgumentException("此连接尚未配置服务端筛选/排序能力，请使用支持这些条件的数据源或调整映射");
    Runnable release = permits.acquire();
    try {
      return readPreview(id, request, actor, started, reference);
    } finally {
      release.run();
    }
  }

  private ReadResult readPreview(long id, ReadRequest request, String actor, long started, Instant reference) {
    PreviewInspection inspection = inspectPreview(id, request);
    QuerySafety.validate(request, inspection.preview().fields());
    try (var lease = connections.lease(id)) {
      var session = lease.session();
      var resolved = request.resolveRelativeTime(reference);
      // The new lease rechecks current credentials and connection policy before dispatch.
      ReadResult result = session == inspection.session()
          ? inspection.preview().reader().read(resolved)
          : session.read(resolved);
      audit.record(actor, "DATA_OBJECT_PREVIEW", String.valueOf(id), "rows=" + result.rows().size() + ",truncated=" + result.truncated());
      return new ReadResult(result.fields(), result.rows(), result.truncated(), result.completeness(), (System.nanoTime() - started) / 1_000_000);
    } catch (Exception e) {
      audit.record(actor, "DATA_OBJECT_PREVIEW_FAILED", String.valueOf(id), "readFailed=true");
      throw SourceReadFailure.safe(e);
    }
  }

  private PreviewInspection inspectPreview(long id, ReadRequest request) {
    try (var lease = connections.lease(id)) {
      var session = lease.session();
      if (session instanceof DataConnector.PreparedPreviewSession preparing) {
        return new PreviewInspection(session, preparing.preparePreview(request));
      }
      List<Field> fields = List.copyOf(session.fields(request.namespace(), request.object()));
      return new PreviewInspection(session, new DataConnector.PreparedPreview(fields,
          resolved -> session.readPreview(resolved, fields)));
    } catch (Exception failure) {
      throw new ConnectionFailure();
    }
  }

  private record PreviewInspection(DataConnector.Session session, DataConnector.PreparedPreview preview) {}
}
