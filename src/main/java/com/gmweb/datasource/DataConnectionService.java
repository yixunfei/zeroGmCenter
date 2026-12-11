package com.gmweb.datasource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.DataSource;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.DataSourceRouteRepository;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.routing.cache.PreviewCacheDependenciesChanged;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import com.gmweb.service.ServerSourceRoutes;
import java.time.Instant;
import java.util.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DataConnectionService {
  private final DataSourceRepository sources;
  private final DataSourceRouteRepository routes;
  private final ConnectionPolicy policy;
  private final CredentialCipher cipher;
  private final ConnectorCatalog catalog;
  private final ConnectorSessions sessions;
  private final ObjectMapper mapper;
  private final AuditService audit;
  private final com.gmweb.routing.DatasetBindingRepository bindings;
  private final GameEnvironmentRepository environments;
  private final ConnectionCheckRepository checks;
  private final ApplicationEventPublisher events;
  public DataConnectionService(DataSourceRepository sources, DataSourceRouteRepository routes, ConnectionPolicy policy,
      CredentialCipher cipher, ConnectorCatalog catalog, ConnectorSessions sessions, ObjectMapper mapper, AuditService audit,
      com.gmweb.routing.DatasetBindingRepository bindings, GameEnvironmentRepository environments,
      ConnectionCheckRepository checks, ApplicationEventPublisher events) {
    this.sources = sources; this.routes = routes; this.policy = policy; this.cipher = cipher;
    this.catalog = catalog; this.sessions = sessions; this.mapper = mapper; this.audit = audit;
    this.bindings = bindings; this.environments = environments; this.checks = checks;
    this.events = events;
  }
  public List<ConnectionView> list() {
    return sources.findByTenantId(TenantContext.require()).stream().filter(this::managed).map(this::view).toList();
  }
  @Transactional
  public ConnectionView save(Long id, ConnectionForm form, String actor) {
    long tenant = TenantContext.require();
    policy.validate(form.settings(), tenant);
    catalog.require(form.settings().databaseType());
    if (form.name() == null || form.name().isBlank() || form.name().length() > 100)
      throw new IllegalArgumentException("请填写有效的连接名称");
    DataSource source = id == null ? new DataSource() : require(id);
    if (id != null && source.getConfigVersion() != form.version()) throw new IllegalStateException("连接已被其他操作修改，请刷新后重试");
    boolean typeChanged = id != null && !form.settings().databaseType().name().equals(source.getDatabaseType());
    if (typeChanged || form.settings().databaseType() == ConnectorType.HTTP_JSON) source.setEncryptedPassword(null);
    sources.findByTenantIdAndName(tenant, form.name().trim()).filter(other -> !Objects.equals(other.getId(), id))
        .ifPresent(other -> { throw new IllegalArgumentException("连接名称已存在"); });
    source.setTenantId(tenant); source.setName(form.name().trim()); source.setDescription(form.description());
    source.setSourceType("MANAGED"); source.setDatabaseType(form.settings().databaseType().name());
    source.setConnectionId(form.settings().remoteConnectionId());
    source.setConnectionOptions(serialize(form.settings())); source.setEnabled(form.enabled());
    if (form.settings().databaseType() != ConnectorType.HTTP_JSON && form.password() != null && !form.password().isEmpty())
      source.setEncryptedPassword(cipher.encrypt(form.password(), tenant));
    if (form.settings().databaseType() != ConnectorType.HTTP_JSON && source.getEncryptedPassword() == null)
      throw new IllegalArgumentException("首次配置数据库连接需要提供只读账号密码");
    source.setLastTestedAt(null); source.setLastTestSuccess(null); source.setLastTestError(null);
    source = sources.saveAndFlush(source);
    if (id != null) sessions.invalidate(tenant, id);
    audit.record(actor, "DATA_CONNECTION_SAVED", String.valueOf(source.getId()), "type=" + source.getDatabaseType() + ",version=" + source.getConfigVersion());
    events.publishEvent(new PreviewCacheDependenciesChanged(tenant));
    return view(source);
  }
  @Transactional
  public void delete(long id, long version, String actor) {
    DataSource source = require(id);
    if (source.getConfigVersion() != version) throw new IllegalStateException("连接已变更，请刷新");
    ConnectionReferences references = references(source);
    if (references.hasAny())
      throw new IllegalArgumentException("连接仍被引用，无法删除（" + references.summary() + "）。请先在数据集、区服或环境设置中解除引用。");
    sources.delete(source);
    checks.deleteByTenantIdAndDataSourceId(source.getTenantId(), id);
    sessions.invalidate(TenantContext.require(), id);
    audit.record(actor, "DATA_CONNECTION_DELETED", String.valueOf(id), "deleted=true");
    events.publishEvent(new PreviewCacheDependenciesChanged(source.getTenantId()));
  }
  /**
   * Credential rotation with verify-first semantics: the new password is proven against the real
   * data source through a dedicated session before any persisted change; only then is the stored
   * secret replaced and the shared connection pool retired (in-flight requests finish on the old
   * client). The old secret is never echoed or re-validated.
   */
  public ConnectionView rotateCredentials(long id, String password, long version, String actor) {
    DataSource source = require(id);
    ConnectionSettings settings = settings(source);
    if (settings.databaseType() == ConnectorType.HTTP_JSON)
      throw new IllegalArgumentException("HTTP 接口连接使用登记的 API 鉴权，无需轮换数据库密码");
    if (password == null || password.isBlank()) throw new IllegalArgumentException("请输入新密码");
    if (source.getConfigVersion() != version) throw new IllegalStateException("连接已被其他操作修改，请刷新后重试");
    if (!source.isEnabled()) throw new IllegalArgumentException("连接已禁用，请先启用再轮换凭据");
    DataContract.Probe probe;
    try (DataConnector.Session session = catalog.require(settings.databaseType()).open(settings, password, source.getTenantId())) {
      probe = session.probe();
    } catch (Exception e) {
      throw new IllegalArgumentException("新凭据验证失败，已保留原凭据：" + new ConnectionFailure().getMessage());
    }
    if (!probe.success()) throw new IllegalArgumentException("新凭据验证失败，已保留原凭据：" + probe.message());
    long tenant = source.getTenantId();
    String secret = cipher.encrypt(password, tenant);
    Instant now = Instant.now();
    // Atomic guarded swap: version-conditioned so a concurrent edit cannot be silently overwritten.
    if (sources.rotatePassword(tenant, id, version, secret, now) == 0)
      throw new IllegalStateException("连接已被其他操作修改，请刷新后重试");
    long nextVersion = version + 1;
    sessions.invalidate(tenant, id);
    events.publishEvent(new PreviewCacheDependenciesChanged(tenant));
    ConnectionCheck check = new ConnectionCheck();
    check.setTenantId(tenant); check.setDataSourceId(id); check.setConfigVersion(nextVersion);
    check.setSuccess(true); check.setVerification(probe.verification());
    check.setMessage("凭据已轮换并验证：" + probe.message()); check.setLatencyMs(probe.latencyMs());
    checks.save(check);
    checks.trimToRetention(tenant, id);
    audit.record(actor, "DATA_CONNECTION_CREDENTIALS_ROTATED", String.valueOf(id), "version=" + nextVersion);
    // Reflect the persisted state for the response view; this instance is never saved back.
    source.setEncryptedPassword(secret);
    source.setLastTestedAt(now);
    source.setLastTestSuccess(Boolean.TRUE);
    source.setLastTestError(null);
    source.setConfigVersion(nextVersion);
    return view(source);
  }
  /** Real reference counts of a managed connection; delete protection and the UI preview share this truth. */
  public ConnectionReferences references(long id) {
    return references(require(id));
  }
  private ConnectionReferences references(DataSource source) {
    long tenant = source.getTenantId();
    long id = source.getId();
    List<com.gmweb.routing.DatasetBinding> attached = bindings.findByTenantIdAndDataSourceIdOrderByIdAsc(tenant, id);
    long datasets = attached.stream().map(com.gmweb.routing.DatasetBinding::getDatasetId).distinct().count();
    long zoneBindings = routes.countByTenantIdAndDataSourceIdAndPurpose(tenant, id, ServerSourceRoutes.PURPOSE);
    return new ConnectionReferences(datasets, attached.size(),
        routes.countByTenantIdAndDataSourceId(tenant, id) - zoneBindings,
        zoneBindings,
        environments.countByTenantIdAndDataSourceId(tenant, id));
  }
  public DataSource require(long id) {
    return sources.findByTenantIdAndId(TenantContext.require(), id).filter(this::managed)
        .orElseThrow(() -> new IllegalArgumentException("连接不存在"));
  }
  /** Live re-check for streaming reads: the connection must still exist and stay enabled. */
  public void requireEnabled(long id) {
    DataSource source = require(id);
    if (!source.isEnabled()) throw new IllegalArgumentException("连接已禁用");
  }
  public ConnectionSettings settings(DataSource source) {
    try { return mapper.readValue(source.getConnectionOptions(), ConnectionSettings.class); }
    catch (Exception e) { throw new IllegalStateException("连接配置损坏，请重新保存"); }
  }
  public ConnectorSessions.Lease lease(long id) {
    DataSource source = require(id);
    if (!source.isEnabled()) throw new IllegalArgumentException("连接已禁用");
    ConnectionSettings settings = settings(source);
    policy.validate(settings, source.getTenantId());
    String key = source.getTenantId() + ":" + source.getId() + ":" + fingerprint(source);
    return sessions.acquire(key, () -> {
      try { return catalog.require(settings.databaseType()).open(settings, cipher.decrypt(source.getEncryptedPassword(), source.getTenantId()), source.getTenantId()); }
      catch (ConnectionFailure e) { throw e; }
      catch (Exception e) { throw new ConnectionFailure(); }
    });
  }
  public ConnectionView view(DataSource source) {
    return new ConnectionView(source.getId(), source.getName(), source.getDescription(), settings(source), source.isEnabled(),
        source.getEncryptedPassword() != null, source.getConfigVersion(), source.getLastTestedAt(), source.getLastTestSuccess(), source.getLastTestError());
  }
  private boolean managed(DataSource source) { return "MANAGED".equals(source.getSourceType()); }
  private String serialize(ConnectionSettings settings) {
    try { return mapper.writeValueAsString(settings); }
    catch (Exception e) { throw new IllegalArgumentException("连接配置无效"); }
  }
  private String fingerprint(DataSource source) {
    try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
        .digest((source.getConnectionOptions() + ":" + source.getEncryptedPassword()).getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
    catch (Exception e) { throw new IllegalStateException("无法计算配置标识"); }
  }
}
