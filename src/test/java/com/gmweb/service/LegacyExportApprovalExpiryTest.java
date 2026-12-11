package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ExportJob;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.ExportJobApprovalSql;
import com.gmweb.repo.ExportJobApprovalStore;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Real H2 SQL/transaction gate for legacy LR-02; no JVM-clock expiry comparisons. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:legacy-approval-expiry;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=none", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.scheduler.recovery.enabled=false",
    "app.platform.worker.fixed-delay-ms=3600000",
    "spring.task.scheduling.enabled=false", "spring.datasource.hikari.maximum-pool-size=12"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(LegacyExpiryTestObserver.class)
class LegacyExportApprovalExpiryTest {
  @Autowired ExportJobService service;
  @Autowired ExportJobRepository jobs;
  @Autowired ExportJobApprovalSql approvalSql;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @Autowired DataSource dataSource;
  @Autowired PlatformTransactionManager transactionManager;
  @Autowired LegacyExpiryTestObserver observer;
  @SpyBean ExportJobApprovalStore approvals;
  @SpyBean LegacyExportApprovalExpiryService expiry;
  @SpyBean AuditService audit;
  @SpyBean QueryEngineService queries;
  @SpyBean LegacyExportExecutionSubjectService subject;
  @MockBean AuthorizationService authorization;
  @MockBean FieldPolicyService fieldPolicies;
  @MockBean ObjectStore objectStore;
  @MockBean DailyExportQuota quotas;
  @MockBean MetricsService metrics;
  // Isolate this expiry witness from unrelated command-drain pollers.
  @MockBean CommandWorker commandWorker;
  @MockBean UnifiedTaskWorker unifiedTaskWorker;
  @MockBean MailScheduler mailScheduler;
  @MockBean OutboxWorker outboxWorker;

  @BeforeEach
  void clean() {
    TenantContext.set(1L);
    reset(approvals, expiry, audit, queries);
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM audit_logs");
    observer.reset();
  }

  @AfterEach
  void clearContext() {
    reset(approvals, expiry, audit, queries);
    observer.reset();
    TenantContext.clear();
    TenantContext.set(1L);
  }

  @Test
  void claimRejectsExpiredPending() {
    long id = insert(1L, "PENDING", "APPROVED", -60);

    assertThat(jobs.claim(tenant(id), id, Instant.now())).isZero();
    assertThat(jobs.claim(tenant(id), id, Instant.now())).isZero();
    assertThat(state(id, "status")).isEqualTo("PENDING");
    assertThat(expiryAuditCount(id)).isZero();
  }

  @Test
  void sharedExpiryPredicatesAtExactDbNow() {
    String sql = "WITH boundary AS (SELECT "
        + (approvalSql.claimablePredicate("x").contains("UTC_TIMESTAMP")
            ? "UTC_TIMESTAMP(6)" : "CURRENT_TIMESTAMP(6)")
        + " AS approval_valid_until FROM (SELECT 1 AS x)) SELECT"
        + " CASE WHEN " + approvalSql.claimablePredicate("boundary.approval_valid_until")
        + " THEN 1 ELSE 0 END AS claimable,"
        + " CASE WHEN " + approvalSql.expiryDuePredicate("boundary.approval_valid_until")
        + " THEN 1 ELSE 0 END AS expired FROM boundary";
    Map<String, Object> boundary = jdbc.queryForMap(sql);
    assertThat(((Number) boundary.get("CLAIMABLE")).intValue()).isZero();
    assertThat(((Number) boundary.get("EXPIRED")).intValue()).isEqualTo(1);
    String inclusiveClaim = sql.replace(">CURRENT_TIMESTAMP(6)", ">=CURRENT_TIMESTAMP(6)");
    assertThat(inclusiveClaim).isNotEqualTo(sql);
    assertThat(((Number) jdbc.queryForMap(inclusiveClaim).get("CLAIMABLE"))
        .intValue()).isEqualTo(1);
    String exclusiveExpiry = sql.replace("<=CURRENT_TIMESTAMP(6)", "<CURRENT_TIMESTAMP(6)");
    assertThat(exclusiveExpiry).isNotEqualTo(sql);
    assertThat(((Number) jdbc.queryForMap(exclusiveExpiry).get("EXPIRED"))
        .intValue()).isZero();
    assertThat(approvalSql.lockExpiryCandidateSql()).contains("FOR UPDATE")
        .contains(approvalSql.expiryDuePredicate("approval_valid_until"));
  }

  @Test
  void missingAndInvalidConfigurationHaveExplicitSemantics() {
    var runner = new ApplicationContextRunner().withUserConfiguration(LegacyExportApprovalValidityConfig.class);
    runner.run(context -> assertThat(context.getBean(LegacyExportApprovalValidityConfig.class).seconds()).isNull());
    for (String value : List.of("0", "-1", "abc")) {
      runner.withPropertyValues(LegacyExportApprovalValidityConfig.PROPERTY + "=" + value)
          .run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining(
                LegacyExportApprovalValidityConfig.PROPERTY);
          });
    }
    runner.withPropertyValues(LegacyExportApprovalValidityConfig.PROPERTY + "=3600")
        .run(context -> assertThat(context.getBean(LegacyExportApprovalValidityConfig.class).seconds())
            .isEqualTo(3600L));
  }

  @Test
  void unconfiguredDecisionWritesNullAndExpiredVerdictIsIdempotent() throws Exception {
    TenantContext.set(1L);
    long id = insert(1L, "PENDING_APPROVAL", "PENDING", null);
    ExportJob approved = service.approve(id, true, "approver");
    assertThat(approved.getApprovalDecidedAt()).isNotNull();
    assertThat(approved.getApprovalValidUntil()).isNull();
    assertThat(json.writeValueAsString(approved)).contains("approvalDecidedAt");
    assertThat(json.readTree(json.writeValueAsString(approved)).has("approvalValidUntil")).isTrue();
    long expired = insert(1L, "REJECTED", "EXPIRED", -60);
    jdbc.update("UPDATE export_jobs SET approval_expired_at="
        + "DATEADD('SECOND',-30,CURRENT_TIMESTAMP(6)) WHERE id=?", expired);
    Timestamp before = timestamp(expired, "updated_at");
    Timestamp expiredAt = timestamp(expired, "approval_expired_at");
    for (boolean direction : List.of(true, false)) {
      ExportJob current = service.approve(expired, direction, "approver");
      assertThat(current.getStatus()).isEqualTo("REJECTED");
      assertThat(current.getApprovalState()).isEqualTo("EXPIRED");
      assertThat(timestamp(expired, "updated_at")).isEqualTo(before);
    }
    assertThat(auditCount(expired)).isZero();
    assertThat(timestamp(expired, "approval_expired_at")).isEqualTo(expiredAt);
    verify(expiry, never()).expireIfDue(anyLong(), anyLong());
  }

  @ParameterizedTest
  @ValueSource(strings = {"PENDING", "FAILED"})
  void expiredPendingOrFailedTerminalizesAfterRealZeroClaim(String initial) {
    long id = insert(1L, initial, "APPROVED", -60);

    ExportJob result = service.run(id);

    assertThat(result.getStatus()).isEqualTo("REJECTED");
    assertThat(result.getApprovalState()).isEqualTo("EXPIRED");
    assertThat(instant(id, "approval_expired_at")).isNotNull();
    Map<String, Object> event = expiryAudit(id);
    assertThat(event).containsEntry("OPERATOR", LegacyExportApprovalExpiryService.OPERATOR)
        .containsEntry("TENANT_ID", 1L);
    assertThat((String) event.get("DETAIL")).contains("exportJobId=" + id)
        .contains("fromStatus=" + initial).contains("validUntil=").contains("decidedAt=");
    verify(expiry).expireIfDue(1L, id);
  }

  @Test
  void nullGrandfatherAndExcludedStatesAreNeverExpired() {
    List<Long> protectedIds = new ArrayList<>();
    long grandfather = insert(1L, "PENDING", "APPROVED", null);
    long noApproval = insert(1L, "PENDING", "NOT_REQUIRED", null);
    long pendingApproval = insert(1L, "PENDING_APPROVAL", "PENDING", -60);
    long manualRejected = insert(1L, "REJECTED", "REJECTED", -60);
    long alreadyExpired = insert(1L, "REJECTED", "EXPIRED", -60);
    assertThat(jobs.claim(tenant(grandfather), grandfather, Instant.now()))
        .as("grandfather row %s tenant %s valid_until %s", grandfather, tenant(grandfather),
            timestamp(grandfather, "approval_valid_until")).isEqualTo(1);
    assertThat(expiry.expireIfDue(tenant(grandfather), grandfather)).isFalse();
    assertThat(jobs.claim(tenant(noApproval), noApproval, Instant.now())).isEqualTo(1);
    for (long id : List.of(grandfather, noApproval)) {
      jdbc.update("UPDATE export_jobs SET status='SUCCEEDED', token_expires_at="
          + "DATEADD('SECOND',-1,CURRENT_TIMESTAMP(6)) WHERE id=?", id);
      protectedIds.add(id);
    }
    protectedIds.add(pendingApproval);
    protectedIds.add(manualRejected);
    protectedIds.add(alreadyExpired);
    for (String status : List.of("RUNNING", "SUCCEEDED", "EXPIRED")) {
      protectedIds.add(insert(1L, status, "APPROVED", -60));
    }
    for (long id : protectedIds) {
      String before = state(id, "status") + "/" + state(id, "approval_state");
      assertThat(expiry.expireIfDue(tenant(id), id)).isFalse();
      assertThat(state(id, "status") + "/" + state(id, "approval_state")).isEqualTo(before);
      assertThat(expiryAuditCount(id)).isZero();
    }
    assertThat(expiry.expireIfDue(1L, 999999L)).isFalse();
    assertThat(expiry.expireIfDue(2L, pendingApproval)).isFalse();
  }

  @Test
  void concurrentExpiryHasOneWinnerAndOneAudit() throws Exception {
    long id = insert(1L, "PENDING", "APPROVED", -60);
    CountDownLatch firstWrite = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    AtomicInteger calls = new AtomicInteger();
    AtomicInteger writes = new AtomicInteger();
    doAnswer(invocation -> {
      int result = (int) invocation.callRealMethod();
      if (calls.getAndIncrement() == 0) {
        writes.set(result);
        firstWrite.countDown();
        await(releaseFirst);
      }
      return result;
    }).when(approvals).expireExpired(tenant(id), id);
    long tenant = tenant(id);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Boolean> first = pool.submit(() -> withTenant(tenant, () -> expiry.expireIfDue(tenant, id)));
      assertThat(firstWrite.await(30, TimeUnit.SECONDS)).isTrue();
      Future<Boolean> second = pool.submit(() -> withTenant(tenant, () -> expiry.expireIfDue(tenant, id)));
      releaseFirst.countDown();
      List<Boolean> results = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
      assertThat(results).containsExactlyInAnyOrder(true, false);
      assertThat(writes).hasValue(1);
      assertThat(expiryAuditCount(id)).isEqualTo(1);
    } finally {
      releaseFirst.countDown();
      pool.shutdownNow();
      assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void auditFailureRollsBackStatusAndAudit() {
    long id = insert(7L, "PENDING", "APPROVED", -60);
    TenantContext.set(99L);
    TenantContext.setGame(123L);
    TenantContext.setActor("caller");
    doThrow(new IllegalStateException("expiry-audit-failure"))
        .when(audit).record(eq(LegacyExportApprovalExpiryService.OPERATOR),
            eq(LegacyExportApprovalExpiryService.ACTION), anyString(), anyString());

    assertThatThrownBy(() -> expiry.expireIfDue(tenant(id), id)).hasMessage("expiry-audit-failure");

    assertThat(state(id, "status")).isEqualTo("PENDING");
    assertThat(state(id, "approval_state")).isEqualTo("APPROVED");
    assertThat(expiryAuditCount(id)).isZero();
    assertThat(TenantContext.require()).isEqualTo(99L);
    assertThat(TenantContext.gameId()).isEqualTo(123L);
    assertThat(TenantContext.actor()).isEqualTo("caller");
  }

  @Test
  void claimZeroStartsExpiryAfterClaimTransaction() {
    long id = insert(1L, "PENDING", "APPROVED", -60);
    observer.observeJob(id);
    observeTransactionConnection(id);

    service.run(id);

    assertThat(observer.beforeActual()).isFalse();
    assertThat(observer.sameManagedConnection())
        .as("scoped expiry transaction observations: %s", observer.observations()).isTrue();
    assertThat(observer.sqlPhases()).containsExactly("lock", "update", "audit");
    assertThat(observer.observations()).allMatch(sample -> sample.startsWith("main connection="));
    assertThat(observer.autoCommit()).isFalse();
    assertThat(state(id, "status")).isEqualTo("REJECTED");
    assertThat(expiryAuditCount(id)).isEqualTo(1);
  }

  @Test
  void auditFailureInObservedExpiryRollsBackBoth() {
    long id = insert(1L, "PENDING", "APPROVED", -60);
    observer.observeJob(id);
    observeTransactionConnection(id);
    doAnswer(invocation -> {
      observer.recordPhase("audit");
      observer.recordConnection(dataSource);
      throw new IllegalStateException("atomic-expiry-audit");
    }).when(audit).record(eq(LegacyExportApprovalExpiryService.OPERATOR),
        eq(LegacyExportApprovalExpiryService.ACTION), anyString(), anyString());

    assertThatThrownBy(() -> service.run(id)).hasMessage("atomic-expiry-audit");

    assertThat(observer.beforeActual()).isFalse();
    assertThat(observer.autoCommit()).isFalse();
    assertThat(observer.sqlPhases()).containsExactly("lock", "update", "audit");
    assertThat(observer.sameManagedConnection()).isTrue();
    assertThat(state(id, "status")).isEqualTo("PENDING");
    assertThat(expiryAuditCount(id)).isZero();
  }

  @Test
  void successfulClaimIsVisibleBeforeExecutionFinishes() throws Exception {
    org.mockito.Mockito.doReturn(LegacyExportExecutionSubjectService.Decision.ALLOWED)
        .when(subject).review(any(), any(), any(), any());
    TenantContext.set(1L);
    QueryDefinition definition = new QueryDefinition();
    definition.setId(10L);
    definition.setTenantId(1L);
    definition.setQueryKey("legacy-export");
    definition.setSourceRef("audit-logs");
    definition.setSourceKind("JPA");
    definition.setDefinitionJson("{}");
    definition.setStatus("PUBLISHED");
    definition.setExportAllowed(true);
    org.mockito.Mockito.doReturn(definition).when(queries).definition("legacy-export");
    org.mockito.Mockito.lenient()
        .doReturn(List.of("action"))
        .when(queries)
        .selectedFields(org.mockito.ArgumentMatchers.any(ResolvedDefinition.class));
    org.mockito.Mockito.when(fieldPolicies.exportableFields("audit-logs", List.of("action")))
        .thenReturn(Set.of("action"));
    CountDownLatch executing = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean transactionDuringExecution = new AtomicBoolean(true);
    doAnswer(invocation -> {
      transactionDuringExecution.set(TransactionSynchronizationManager.isActualTransactionActive());
      executing.countDown();
      await(release);
      return invocation.callRealMethod();
    }).when(queries).runResolved(
        org.mockito.ArgumentMatchers.any(ResolvedDefinition.class), eq(1L),
        org.mockito.ArgumentMatchers.any(LegacyArtifactScope.class),
        org.mockito.ArgumentMatchers.any());
    org.mockito.Mockito.lenient().when(fieldPolicies.decide(anyString(), anyString(), any()))
        .thenReturn(new FieldPolicyService.Decision(true, false, null, null));
    long id = insert(1L, "PENDING", "APPROVED", 60);
    jdbc.update("UPDATE export_jobs SET query_key='legacy-export', query_json=? WHERE id=?",
        "{\"_exportFields\":[\"action\"],\"_sourceRef\":\"audit-logs\"}", id);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    Future<ExportJob> running = pool.submit(() -> {
      TenantContext.set(1L);
      try {
        return service.run(id);
      } finally {
        TenantContext.clear();
      }
    });
    try {
      assertThat(executing.await(30, TimeUnit.SECONDS)).isTrue();
      try (var observerConnection = dataSource.getConnection();
          var query = observerConnection.prepareStatement(
              "SELECT status FROM export_jobs WHERE tenant_id=1 AND id=?")) {
        query.setLong(1, id);
        try (var result = query.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getString(1)).isEqualTo("RUNNING");
        }
      }
      assertThat(transactionDuringExecution).isFalse();
      verify(expiry, never()).expireIfDue(anyLong(), anyLong());
    } finally {
      release.countDown();
      assertThat(running.get(30, TimeUnit.SECONDS).getStatus()).isEqualTo("SUCCEEDED");
      pool.shutdownNow();
      assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(expiry.expireIfDue(1L, id)).isFalse();
    assertThat(expiryAuditCount(id)).isZero();
  }

  @Test
  void auditTenantAndDetailStayWithinColumnLimit() {
    long id = insert(1L, "FAILED", "APPROVED", -60);
    long tenant = tenant(id);
    TenantContext.set(tenant);
    assertThat(expiry.expireIfDue(tenant, id)).isTrue();
    Map<String, Object> event = expiryAudit(id);
    assertThat(event).containsEntry("TENANT_ID", tenant);
    assertThat(((String) event.get("DETAIL")).length()).isLessThanOrEqualTo(2000);
    assertThat(TenantContext.require()).isEqualTo(tenant);
  }

  private void observeTransactionConnection() {
    observeTransactionConnection(-1);
  }

  private void observeTransactionConnection(long observedJobId) {
    doAnswer(invocation -> {
      long jobId = invocation.getArgument(1);
      if (!observer.accepts(jobId)) return invocation.callRealMethod();
      observer.recordPhase("lock");
      observer.recordConnection(dataSource);
      return invocation.callRealMethod();
    }).when(approvals).lockExpiryCandidate(anyLong(), anyLong());
    doAnswer(invocation -> {
      long jobId = invocation.getArgument(1);
      if (!observer.accepts(jobId)) return invocation.callRealMethod();
      observer.recordPhase("update");
      observer.recordConnection(dataSource);
      return invocation.callRealMethod();
    }).when(approvals).expireExpired(anyLong(), anyLong());
    doAnswer(invocation -> {
      long jobId = jobId(invocation.getArgument(3));
      if (!observer.accepts(jobId)) return invocation.callRealMethod();
      observer.recordPhase("audit");
      observer.recordConnection(dataSource);
      return invocation.callRealMethod();
    }).when(audit).record(eq(LegacyExportApprovalExpiryService.OPERATOR),
        eq(LegacyExportApprovalExpiryService.ACTION), anyString(), anyString());
  }

  private static long jobId(String detail) {
    return Long.parseLong(detail.substring("exportJobId=".length(), detail.indexOf(',')));
  }

  private long insert(long tenant, String status, String state, Integer offsetSeconds) {
    Long tenantId = jdbc.queryForObject("SELECT MIN(id) FROM tenants", Long.class);
    assertThat(tenantId).as("test data must provide a tenant").isNotNull();
    jdbc.update("INSERT INTO export_jobs(tenant_id,query_key,query_json,format,status,"
        + "requested_by,approval_state,approval_decided_at,approval_valid_until,created_at,updated_at)"
        + " VALUES(?,'legacy','{}','CSV',?,'owner',?,CURRENT_TIMESTAMP(6),"
        + (offsetSeconds == null ? "NULL" : "DATEADD('SECOND',?,CURRENT_TIMESTAMP(6))")
        + ",CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",
        offsetSeconds == null
            ? new Object[] {tenantId, status, state}
            : new Object[] {tenantId, status, state, offsetSeconds});
    return jdbc.queryForObject("SELECT MAX(id) FROM export_jobs", Long.class);
  }

  private long tenant(long id) {
    return jdbc.queryForObject("SELECT tenant_id FROM export_jobs WHERE id=?", Long.class, id);
  }

  private String state(long id, String column) {
    return jdbc.queryForObject("SELECT " + column + " FROM export_jobs WHERE id=?", String.class, id);
  }

  private Instant instant(long id, String column) {
    Timestamp value = timestamp(id, column);
    return value == null ? null : value.toInstant();
  }

  private Timestamp timestamp(long id, String column) {
    return jdbc.queryForObject("SELECT " + column + " FROM export_jobs WHERE id=?",
        Timestamp.class, id);
  }

  private int expiryAuditCount(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='EXPORT_APPROVAL_EXPIRED'"
        + " AND detail LIKE ?", Integer.class, "exportJobId=" + id + ",%");
  }

  private int auditCount(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE detail LIKE ?",
        Integer.class, "exportJobId=" + id + "%");
  }

  private Map<String, Object> expiryAudit(long id) {
    return jdbc.queryForMap("SELECT tenant_id,operator,action,detail FROM audit_logs"
        + " WHERE action='EXPORT_APPROVAL_EXPIRED' AND detail LIKE ?",
        "exportJobId=" + id + ",%");
  }

  private static boolean withTenant(long tenant, java.util.function.Supplier<Boolean> call) {
    TenantContext.set(tenant);
    try {
      return call.get();
    } finally {
      TenantContext.clear();
    }
  }

  static void await(CountDownLatch latch) {
    try {
      if (!latch.await(30, TimeUnit.SECONDS)) throw new AssertionError("bounded test latch timeout");
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(failure);
    }
  }
}
