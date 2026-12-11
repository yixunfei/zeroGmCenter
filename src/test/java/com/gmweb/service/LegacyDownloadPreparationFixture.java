package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gmweb.model.*;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportDownloadLocator.*;
import com.gmweb.service.LegacyExportDownloadPreparationService.*;
import jakarta.persistence.EntityManager;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;

/** Shared small committed fixture, never runs the generation worker or completion pipeline. */
abstract class LegacyDownloadPreparationFixture {
  @Autowired LegacyExportDownloadPreparationService preparation;
  @SpyBean LegacyExportDownloadPreparationStore store;
  @SpyBean LegacyExportDownloadFactsService reader;
  @SpyBean LegacyExportDownloadPolicyService policy;
  @SpyBean LegacyExportDownloadSubjectService subject;
  @SpyBean LegacyExportArtifactFactRepository factRows;
  @Autowired LegacyExportArtifactFactory factory;
  @Autowired ExportJobRepository jobs;
  @Autowired QueryDefinitionRepository definitions;
  @Autowired FieldPolicyRepository fields;
  @Autowired UserRepository users;
  @Autowired TenantMemberRepository members;
  @Autowired MemberRoleAssignmentRepository assignments;
  @Autowired RoleRepository roles;
  @Autowired RolePermissionRepository rolePermissions;
  @Autowired PermissionRepository permissions;
  @Autowired ResourceScopeRepository scopes;
  @Autowired JdbcTemplate jdbc;
  @Autowired DataSource dataSource;
  @Autowired PlatformTransactionManager transactions;
  @Autowired EntityManager entityManager;
  @MockBean ObjectStore objectStore;
  @MockBean MetricsService metrics;
  @MockBean CommandWorker commandWorker;
  @MockBean UnifiedTaskWorker unifiedTaskWorker;
  @MockBean MailScheduler mailScheduler;
  @MockBean OutboxWorker outboxWorker;
  QueryDefinition definition;
  MemberRoleAssignment assignment;
  ExportJob job;
  final List<String> steps = new ArrayList<>();
  final List<Integer> completions = new ArrayList<>();
  Connection pConnection;

  @BeforeEach
  void seed() {
    reset(store, reader, policy, subject, factRows);
    for (String table : List.of("legacy_export_artifact_facts", "export_jobs",
        "decryption_grants", "field_policies", "query_definitions", "audit_logs",
        "member_role_assignments", "role_permissions", "tenant_members", "users",
        "permissions", "resource_scopes", "roles")) jdbc.update("DELETE FROM " + table);
    if (jdbc.queryForObject("SELECT COUNT(*) FROM tenants WHERE id=2", Integer.class) == 0)
      jdbc.update("INSERT INTO tenants(id,tenant_key,name,status) VALUES(2,'prepare-other','prepare-other','ACTIVE')");
    TenantContext.clear();
    TenantContext.set(1L);
    TenantContext.setActor("original-requester");
    authenticate("actual-caller", 1L);
    seedAuthorization();
    definition = new QueryDefinition();
    definition.setTenantId(1L);
    definition.setQueryKey("prepare-fixture");
    definition.setName("prepare fixture");
    definition.setSourceRef("audit-logs");
    definition.setDefinitionJson("{\"fields\":[\"action\"]}");
    definition.setStatus("PUBLISHED");
    definition = definitions.saveAndFlush(definition);
    job = artifact("CSV");
    steps.clear();
    completions.clear();
    pConnection = null;
    observe();
  }

  void seedAuthorization() {
    User user = new User();
    user.setUsername("actual-caller");
    user.setPassword("fixture");
    user.setRole("VIEWER");
    user = users.saveAndFlush(user);
    TenantMember member = new TenantMember();
    member.setTenantId(1L);
    member.setUserId(user.getId());
    member = members.saveAndFlush(member);
    Permission permission = new Permission();
    permission.setPermissionKey("export:download");
    permission.setResource("export");
    permission.setAction("download");
    permission = permissions.saveAndFlush(permission);
    Role role = new Role();
    role.setTenantId(1L);
    role.setRoleKey("PREPARE");
    role.setIdentityKey("prepare-1");
    role.setDisplayName("prepare");
    role = roles.saveAndFlush(role);
    RolePermission grant = new RolePermission();
    grant.setRoleId(role.getId());
    grant.setPermissionId(permission.getId());
    rolePermissions.saveAndFlush(grant);
    ResourceScope scope = new ResourceScope();
    scope.setTenantId(1L);
    scope.setScopeType("GAME");
    scope.setScopeKey("11");
    scope = scopes.saveAndFlush(scope);
    assignment = new MemberRoleAssignment();
    assignment.setTenantMemberId(member.getId());
    assignment.setRoleId(role.getId());
    assignment.setScopeId(scope.getId());
    assignment = assignments.saveAndFlush(assignment);
  }

  ExportJob artifact(String format) {
    return artifact(format, (format.equals("CSV") ? "action\r\nfixture\r\n"
        : "[{\"action\":\"fixture\"}]").getBytes(StandardCharsets.UTF_8));
  }

  /** Same committed artifact capture, with caller-supplied bytes for observable conversions. */
  ExportJob artifact(String format, byte[] bytes) {
    ExportJob row = new ExportJob();
    row.setTenantId(1L);
    row.setQueryKey(definition.getQueryKey());
    row.setRequestedBy("original-requester");
    row.setFormat(format);
    row.setStatus(ExportJob.RUNNING);
    row = jobs.saveAndFlush(row);
    var scope = new LegacyExportArtifactFacts.ArtifactScope(
        new LegacyArtifactScope(11L, 22L, 33L), 11L, 22L, 11L);
    var draft = factory.capture(row, ResolvedDefinition.of(definition),
        ExportProjectionPlan.of(1, List.of(new ExportColumnRule("action",
            ExportColumnRule.CLEAR, null, ExportColumnRule.ABSENT))), List.of("action"),
        Map.of(), Map.of(), scope, "prepare/" + row.getId(), "fixture-mark", bytes, 1);
    var facts = draft.factsAt(Instant.parse("2026-10-29T00:00:00Z"));
    var payload = LegacyExportArtifactFactsCodec.encode(facts);
    var fact = new LegacyExportArtifactFact();
    fact.setTenantId(1L);
    fact.setExportJobId(row.getId());
    fact.setSchemaVersion(facts.schemaVersion());
    fact.setGeneratedAt(facts.generation().generatedAt());
    fact.setPayloadJson(new String(payload.copyPayload(), StandardCharsets.UTF_8));
    fact.setPayloadSha256(payload.sha256());
    fact = factRows.saveAndFlush(fact);
    row.setArtifactFactsId(fact.getId());
    row.setObjectKey(facts.identity().objectKey());
    row.setWatermark(facts.identity().watermark());
    row.setStatus(ExportJob.SUCCEEDED);
    row.setDownloadCount(7);
    row.setDownloadToken("Prepare-Mixed-" + row.getId());
    row.setTokenExpiresAt(Instant.parse("2030-01-02T03:04:05Z"));
    row.setUpdatedAt(Instant.parse("2020-01-02T03:04:05Z"));
    return jobs.saveAndFlush(row);
  }

  void observe() {
    doAnswer(call -> {
      pConnection = null;
      mark("lock");
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override public void afterCompletion(int status) { completions.add(status); }
      });
      return call.callRealMethod();
    }).when((LegacyExportDownloadPreparationStore) org.springframework.test.util.AopTestUtils.getUltimateTargetObject(store))
        .lockCurrent(anyLong(), any());
    doAnswer(call -> { mark("facts"); return call.callRealMethod(); })
        .when(reader).read(anyLong(), any());
    doAnswer(call -> { mark("policy"); return call.callRealMethod(); })
        .when(policy).review(anyLong(), any());
    doAnswer(call -> { mark("subject"); return call.callRealMethod(); })
        .when(subject).review(anyLong(), any());
  }

  void mark(String step) {
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
    Connection connection = DataSourceUtils.getConnection(dataSource);
    try {
      if (pConnection == null) pConnection = connection;
      assertThat(connection).isSameAs(pConnection);
    } finally { DataSourceUtils.releaseConnection(connection, dataSource); }
    steps.add(step);
  }

  void authenticate(String name, Long tenant) {
    var auth = new UsernamePasswordAuthenticationToken(name, null, List.of());
    auth.setDetails(tenant);
    SecurityContextHolder.getContext().setAuthentication(auth);
  }

  PreparedDownload prepare() { return preparation.prepare(1L, new ById(job.getId())); }

  void unchanged(Runnable call) { effects(call, false); }

  void effects(Runnable call, boolean expires) {
    var beforeJobs = snapshot("export_jobs");
    var beforeFacts = snapshot("legacy_export_artifact_facts");
    var beforeAudit = snapshot("audit_logs");
    var context = TenantContext.snapshot();
    var auth = SecurityContextHolder.getContext().getAuthentication();
    clearInvocations(objectStore, metrics);
    call.run();
    verifyNoInteractions(objectStore, metrics);
    var afterJobs = snapshot("export_jobs");
    if (expires) {
      for (int i = 0; i < beforeJobs.size(); i++) {
        if (!beforeJobs.get(i).get("id").equals(job.getId().toString())) continue;
        assertThat(afterJobs.get(i).get("status")).isEqualTo(ExportJob.EXPIRED);
        assertThat(afterJobs.get(i).get("updated_at")).isNotEqualTo(beforeJobs.get(i).get("updated_at"));
        beforeJobs.get(i).remove("status"); afterJobs.get(i).remove("status");
        beforeJobs.get(i).remove("updated_at"); afterJobs.get(i).remove("updated_at");
      }
    }
    assertThat(afterJobs).isEqualTo(beforeJobs);
    assertThat(snapshot("legacy_export_artifact_facts")).isEqualTo(beforeFacts);
    assertThat(snapshot("audit_logs")).isEqualTo(beforeAudit);
    assertThat(TenantContext.snapshot()).isEqualTo(context);
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(auth);
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
  }

  List<Map<String, String>> snapshot(String table) {
    return jdbc.query("SELECT * FROM " + table + " ORDER BY id", (rs, index) -> {
      Map<String, String> values = new LinkedHashMap<>();
      for (int c = 1; c <= rs.getMetaData().getColumnCount(); c++)
        values.put(rs.getMetaData().getColumnLabel(c).toLowerCase(Locale.ROOT), rs.getString(c));
      return values;
    });
  }

  void contender(Connection connection, long tenant, long id) throws SQLException {
    try (var statement = connection.prepareStatement(
        "SELECT id FROM export_jobs WHERE tenant_id=? AND id=? FOR UPDATE")) {
      statement.setLong(1, tenant);
      statement.setLong(2, id);
      try (var result = statement.executeQuery()) { assertThat(result.next()).isTrue(); }
    }
  }

  Connection dedicatedConnection() throws SQLException {
    var pool = dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class);
    return java.sql.DriverManager.getConnection(pool.getJdbcUrl(), pool.getUsername(), pool.getPassword());
  }

  @AfterEach
  void clear() {
    reset(store, reader, policy, subject, factRows);
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }
}
