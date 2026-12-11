package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ExportJob;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.ExportJobApprovalSql;
import com.gmweb.repo.ExportJobApprovalStore;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Real single-process MySQL gate for LR-02; all expiry decisions use the DB clock. */
@SpringBootTest(properties = {
    "spring.jpa.hibernate.ddl-auto=validate", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.platform.worker.fixed-delay-ms=3600000",
    "app.scheduler.fixed-delay-ms=3600000", "app.scheduler.recovery.enabled=false",
    "spring.task.scheduling.enabled=false", "spring.datasource.hikari.maximum-pool-size=12",
    "spring.datasource.hikari.connection-timeout=10000",
    "spring.datasource.hikari.connection-init-sql=SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ",
    "outbox.worker.fixed-delay-ms=3600000", "mail.scheduler.fixed-delay-ms=3600000",
    "app.platform.export.legacy.approval-validity-seconds=3600"
})
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportApprovalExpiryMysqlTest {
  private static final int TIMEOUT_SECONDS = 30;
  private static String adminUrl;
  private static String adminUser;
  private static String adminPassword;
  private static String schema;

  @Autowired ExportJobService service;
  @Autowired ExportJobRepository jobs;
  @Autowired ExportJobApprovalSql approvalSql;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @Autowired DataSource dataSource;
  @Autowired PlatformTransactionManager transactionManager;
  @Autowired jakarta.persistence.EntityManagerFactory entityManagerFactory;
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
  @MockBean TaskScheduler taskScheduler;

  private final MysqlExpiryObserver observer = new MysqlExpiryObserver();

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    JsonNode descriptor = new ObjectMapper().readTree(
        Files.readString(Path.of(System.getenv("GM_PLATFORM_MYSQL"))));
    adminUrl = descriptor.path("url").asText();
    adminUser = descriptor.path("username").asText();
    adminPassword = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    schema = "H20_LR02_" + Long.toUnsignedString(System.nanoTime(), 36);
    try (Connection connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4");
    }
    properties.add("spring.datasource.url", LegacyExportApprovalExpiryMysqlTest::testUrl);
    properties.add("spring.datasource.username", () -> adminUser);
    properties.add("spring.datasource.password", () -> adminPassword);
  }

  @BeforeEach
  void clean() {
    reset(approvals, expiry, audit, queries);
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM audit_logs");
    observer.reset();
    TenantContext.set(defaultTenant());
  }

  @AfterEach
  void clearContext() {
    reset(approvals, expiry, audit, queries);
    observer.reset();
    TenantContext.clear();
  }

  @AfterAll
  static void dropSchema() throws Exception {
    if (adminUrl == null) return;
    try (Connection connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("DROP SCHEMA IF EXISTS `" + schema + "`");
      try (PreparedStatement query = connection.prepareStatement(
          "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name=?")) {
        query.setString(1, schema);
        try (ResultSet result = query.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getInt(1)).as("only this test schema is dropped").isZero();
        }
      }
    }
  }

  @Test
  void migrationMappingAndBothDecisionDirectionsUseDbClock() throws Exception {
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history "
        + "WHERE success=1 AND version IN ('54','55')", Integer.class)).isEqualTo(2);
    for (String column : List.of("approval_decided_at", "approval_valid_until", "approval_expired_at")) {
      assertNullableTimestamp(column);
    }
    assertThat(jdbc.queryForObject("SELECT @@transaction_isolation", String.class))
        .isEqualTo("REPEATABLE-READ");
    assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("+00:00");

    long approvedId = insert("PENDING_APPROVAL", "PENDING", null);
    long tenant = tenant(approvedId);
    ExportJob approved = service.approve(approvedId, true, "approver");
    assertDecision(approvedId, true);
    ExportJob mapped = jobs.findByTenantIdAndId(tenant, approvedId).orElseThrow();
    assertThat(mapped.getApprovalDecidedAt()).isEqualTo(approved.getApprovalDecidedAt());
    assertThat(mapped.getApprovalValidUntil()).isEqualTo(approved.getApprovalValidUntil());
    long decidedEpoch = epochSeconds(approvedId, "approval_decided_at");
    long validEpoch = epochSeconds(approvedId, "approval_valid_until");
    assertThat(validEpoch - decidedEpoch).isEqualTo(3600);
    assertThat(epochMicros(approvedId, "approval_decided_at")).isEqualTo(epochMicros(approved.getApprovalDecidedAt()));
    assertThat(epochMicros(approvedId, "approval_valid_until")).isEqualTo(epochMicros(approved.getApprovalValidUntil()));
    assertThat(mapped.getApprovalDecidedAt()).isEqualTo(approved.getApprovalDecidedAt());
    assertThat(mapped.getApprovalValidUntil()).isEqualTo(approved.getApprovalValidUntil());
    JsonNode body = json.readTree(json.writeValueAsString(mapped));
    assertThat(body.has("approvalDecidedAt")).isTrue();
    assertThat(body.has("approvalValidUntil")).isTrue();
    assertThat(body.has("approvalExpiredAt")).isTrue();
    assertThat(body.get("approvalExpiredAt").isNull()).isTrue();
    assertThat(Instant.parse(body.get("approvalDecidedAt").asText()))
        .isEqualTo(mapped.getApprovalDecidedAt());
    assertThat(Instant.parse(body.get("approvalValidUntil").asText()))
        .isEqualTo(mapped.getApprovalValidUntil());
    assertThat(jobs.claim(tenant, approvedId, Instant.now())).isEqualTo(1);
    assertThat(state(approvedId, "status")).isEqualTo("RUNNING");

    long rejectedId = insert("PENDING_APPROVAL", "PENDING", null);
    service.approve(rejectedId, false, "rejector");
    assertDecision(rejectedId, false);
  }

  @Test
  void approvalInstantsAndClaimSurviveUtcAndNonUtcSessions() throws Exception {
    Map<String, Long> approvalsByZone = new LinkedHashMap<>();
    Map<String, Long> decisions = new LinkedHashMap<>();
    for (String zone : List.of("+00:00", "+08:00")) {
      long id = insert("PENDING_APPROVAL", "PENDING", null);
      long tenant = tenant(id);
      approvalsByZone.put(zone, id);
      doAnswer(invocation -> {
        try (Connection writer = openZoneConnection(zone)) {
          executeDecision(writer, id, true);
          assertThat(Math.abs(epochSeconds(writer, id, "approval_decided_at")
              - queryLong(writer, "SELECT FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(6)))")))
              .isLessThanOrEqualTo(1);
          return 1;
        }
      }).when(approvals).decide(tenant, id, "approver", true);
      ExportJob approved = service.approve(id, true, "approver");
      long decidedEpoch = epochSeconds(id, "approval_decided_at");
      decisions.put(zone, decidedEpoch);
      assertThat(epochMicros(approved.getApprovalDecidedAt())).isEqualTo(epochMicros(id, "approval_decided_at"));
      assertThat(epochMicros(approved.getApprovalValidUntil())).isEqualTo(epochMicros(id, "approval_valid_until"));
      JsonNode body = json.readTree(json.writeValueAsString(approved));
      assertThat(Instant.parse(body.get("approvalDecidedAt").asText()))
          .isEqualTo(approved.getApprovalDecidedAt());
      assertThat(Instant.parse(body.get("approvalValidUntil").asText()))
          .isEqualTo(approved.getApprovalValidUntil());
      ExportJob jpa = new TransactionTemplate(transactionManager).execute(status ->
          jobs.findByTenantIdAndId(tenant, id).orElseThrow());
      assertThat(jpa.getApprovalDecidedAt()).isEqualTo(approved.getApprovalDecidedAt());
      assertThat(jpa.getApprovalValidUntil()).isEqualTo(approved.getApprovalValidUntil());
      try (Connection writer = openZoneConnection(zone)) {
        assertThat(queryLong(writer, "SELECT ROUND(UNIX_TIMESTAMP(approval_valid_until)"
            + "-UNIX_TIMESTAMP(approval_decided_at)) FROM export_jobs WHERE id=" + id)).isEqualTo(3600);
      }
    }
    assertThat(decisions.get("+08:00") - decisions.get("+00:00")).isBetween(0L, 1L);

    for (String zone : List.of("+00:00", "+08:00")) {
      long id = approvalsByZone.get(zone);
      long tenant = tenant(id);
      try (Connection reader = openZoneConnection(zone)) {
        assertThat(epochMicros(reader, id, "approval_decided_at"))
            .isEqualTo(epochMicros(readApproval(reader, id, "approval_decided_at")));
        assertThat(epochMicros(reader, id, "approval_valid_until"))
            .isEqualTo(epochMicros(readApproval(reader, id, "approval_valid_until")));
        assertThat(readApproval(reader, id, "approval_decided_at"))
            .isEqualTo(jdbcInstant(id, "approval_decided_at"));
        ExportJob jpa = readJpaOnSession(reader, tenant, id);
        assertThat(epochMicros(jpa.getApprovalDecidedAt()))
            .isEqualTo(epochMicros(reader, id, "approval_decided_at"));
        assertThat(epochMicros(jpa.getApprovalValidUntil()))
            .isEqualTo(epochMicros(reader, id, "approval_valid_until"));
        JsonNode body = json.readTree(json.writeValueAsString(jpa));
        assertThat(Instant.parse(body.get("approvalDecidedAt").asText()))
            .isEqualTo(jpa.getApprovalDecidedAt());
        assertThat(Instant.parse(body.get("approvalValidUntil").asText()))
            .isEqualTo(jpa.getApprovalValidUntil());
        assertThat(sessionApprovalStore(reader).locked(tenant, id).orElseThrow()
            .getApprovalDecidedAt()).isEqualTo(jpa.getApprovalDecidedAt());
        assertThat(sessionApprovalStore(reader).lockExpiryCandidate(tenant, id).orElseThrow()
            .validUntil()).isEqualTo(jpa.getApprovalValidUntil());
      }
    }
    for (String zone : List.of("+00:00", "+08:00")) {
      long id = approvalsByZone.get(zone);
      for (int offset : List.of(3600, -60)) {
        setDeadlineByUtcEpoch(id, decisions.get(zone) + offset);
        for (String claimZone : List.of(zone, "+08:00".equals(zone) ? "+00:00" : "+08:00")) {
          try (Connection claimer = openZoneConnection(claimZone)) {
            jdbc.update("UPDATE export_jobs SET status='PENDING' WHERE id=?", id);
            int claimed = executeClaim(claimer, id);
            assertThat(claimed).as("zone %s offset %s", claimZone, offset)
                .isEqualTo(offset > 0 ? 1 : 0);
          }
        }
      }
    }
    for (String zone : List.of("+00:00", "+08:00")) {
      long rejected = insert("PENDING_APPROVAL", "PENDING", null);
      try (Connection writer = openZoneConnection(zone)) {
        executeDecision(writer, rejected, false);
        assertThat(Math.abs(epochSeconds(writer, rejected, "approval_decided_at")
            - queryLong(writer, "SELECT FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(6)))")))
            .isLessThanOrEqualTo(1);
        assertThat(epochSeconds(writer, rejected, "approval_valid_until")
            - epochSeconds(writer, rejected, "approval_decided_at")).isEqualTo(3600);
      }
      expireInSessionWithAbsoluteAudit(zone);
    }
  }

  @ParameterizedTest(name = "epoch mapping {0}")
  @ValueSource(strings = {"default-local-to-utc", "explicit-utc-to-plus-eight", "default-local-to-system"})
  void defaultAndMismatchedDriverZonesPreserveApprovalEpochAndOrdinarySave(String scenario)
      throws Exception {
    String sessionZone = scenario.equals("default-local-to-utc") ? "+00:00"
        : scenario.equals("default-local-to-system") ? "SYSTEM" : "+08:00";
    String url = scenarioUrl(scenario, sessionZone);
    if (scenario.equals("explicit-utc-to-plus-eight")) {
      assertThat(url).contains("connectionTimeZone=UTC");
    } else {
      assertThat(url).doesNotContain("connectionTimeZone=").doesNotContain("forceConnectionTimeZoneToSession=");
    }
    String expectedSystemZone;
    try (Connection connection = openZoneConnection(sessionZone, url)) {
      expectedSystemZone = queryString(connection, "SELECT @@global.system_time_zone");
    }
    long id = insert("PENDING_APPROVAL", "PENDING", null);
    long tenant = tenant(id);
    jdbc.update("UPDATE export_jobs SET approval_expired_at=FROM_UNIXTIME(1700000000.123456) WHERE id=?", id);
    try (Connection connection = openZoneConnection(sessionZone, url)) {
      assertThat(queryString(connection, "SELECT @@session.time_zone")).isEqualTo(sessionZone);
      if (scenario.equals("default-local-to-system"))
        assertThat(queryString(connection, "SELECT @@global.system_time_zone"))
            .isEqualTo(expectedSystemZone).isEqualTo("UTC");
      executeDecision(connection, id, true);
    }
    Map<String, Long> before = approvalEpochMicros(id);
    SingleConnectionDataSource pool = connectionDataSource(openZoneConnection(sessionZone, url));
    try {
      ExportJobApprovalStore store = sessionApprovalStore(pool.getConnection());
      var candidate = store.lockExpiryCandidate(tenant, id).orElseThrow();
      assertEpochMicros(candidate.decidedAt(), before.get("approval_decided_at"));
      assertEpochMicros(candidate.validUntil(), before.get("approval_valid_until"));
      try (var session = entityManagerFactory.unwrap(org.hibernate.SessionFactory.class)
          .withOptions().connection(pool.getConnection()).openSession()) {
        var transaction = session.beginTransaction();
        ExportJob managed = session.get(ExportJob.class, id);
        assertApprovalInstants(managed, before, before.get("approval_expired_at"));
        assertThat(json.readTree(json.writeValueAsString(managed)).path("approvalDecidedAt").asText())
            .isEqualTo(iso(managed.getApprovalDecidedAt()));
        assertThat(json.readTree(json.writeValueAsString(managed)).path("approvalValidUntil").asText())
            .isEqualTo(iso(managed.getApprovalValidUntil()));
        managed.setRowCount(19);
        session.flush();
        transaction.commit();
      }
      Map<String, Long> afterSave = approvalEpochMicros(id);
      assertThat(afterSave).containsExactlyInAnyOrderEntriesOf(before);
      assertApprovalInstants(store.locked(tenant, id).orElseThrow(), afterSave,
          afterSave.get("approval_expired_at"));
    } finally {
      pool.destroy();
    }
  }

  @Test
  void unsupportedSessionZoneRejectsDecisionAndClaimBeforeAnyBusinessWrite() throws Exception {
    String url = scenarioUrl("default-local-to-utc", "+00:00");
    long decisionId = insert("PENDING_APPROVAL", "PENDING", null);
    long claimId = insert("PENDING", "APPROVED", 3600);
    Map<String, Object> decisionBefore = timesAndState(decisionId);
    Map<String, Object> claimBefore = timesAndState(claimId);
    int auditBefore = jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs", Integer.class);
    try (Connection connection = DriverManager.getConnection(url, adminUser, adminPassword);
        Statement statement = connection.createStatement()) {
      statement.execute("SET SESSION time_zone='Factory'");
      assertThat(queryString(connection, "SELECT @@session.time_zone")).isEqualTo("Factory");
      assertThatThrownBy(() -> executeDecision(connection, decisionId, true))
          .hasMessageContaining("Factory").hasStackTraceContaining("ZoneId.of");
      assertThat(timesAndState(decisionId)).containsExactlyInAnyOrderEntriesOf(decisionBefore);
      assertThat(timesAndState(claimId)).containsExactlyInAnyOrderEntriesOf(claimBefore);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs", Integer.class))
          .isEqualTo(auditBefore);
      assertThatThrownBy(() -> executeClaim(connection, claimId))
          .hasMessageContaining("Factory").hasStackTraceContaining("ZoneId.of");
      assertThat(timesAndState(decisionId)).containsExactlyInAnyOrderEntriesOf(decisionBefore);
      assertThat(timesAndState(claimId)).containsExactlyInAnyOrderEntriesOf(claimBefore);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs", Integer.class))
          .isEqualTo(auditBefore);
      statement.execute("SET SESSION time_zone='+00:00'");
      executeDecision(connection, decisionId, true);
      assertThat(executeClaim(connection, claimId)).isEqualTo(1);
    }
    assertDecision(decisionId, true);
    assertThat(state(claimId, "status")).isEqualTo("RUNNING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs", Integer.class))
        .isEqualTo(auditBefore);
    assertThat(decisionBefore.get("APPROVAL_DECIDED_AT"))
        .isNotEqualTo(timesAndState(decisionId).get("APPROVAL_DECIDED_AT"));
    assertThat(claimBefore.get("STATUS")).isEqualTo("PENDING");
  }

  private void expireInSessionWithAbsoluteAudit(String zone) throws Exception {
    long id = insert("PENDING", "APPROVED", -60);
    long tenant = tenant(id);
    TenantContext.set(tenant);
    try (Connection session = openZoneConnection(zone)) {
      SingleConnectionDataSource source = connectionDataSource(session);
      assertThat(queryString(session, "SELECT @@session.time_zone")).isEqualTo(zone);
      assertThat(queryString(session, "SELECT @@transaction_isolation")).isEqualTo("REPEATABLE-READ");
      ExportJobApprovalStore sessionStore = sessionApprovalStore(session);
      LegacyExportApprovalExpiryService sessionExpiry =
          new LegacyExportApprovalExpiryService(sessionStore, audit);
      org.springframework.test.util.ReflectionTestUtils.setField(sessionExpiry, "commitHooks",
          new LegacyApprovalCommitHooks(new LegacyApprovalHintReceiver(), new LegacyApprovalHookDiagnostics()));
      var sessionTransactionManager = new DataSourceTransactionManager(source);
      var sourceBoundary = new org.springframework.aop.framework.ProxyFactory(
          new LegacyApprovalSourceBoundary(org.mockito.Mockito.mock(LegacyApprovalT1Coordinator.class)));
      sourceBoundary.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
          sessionTransactionManager, new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
      org.springframework.test.util.ReflectionTestUtils.setField(sessionExpiry, "sourceDispatcher",
          new LegacyApprovalSourceDispatcher((LegacyApprovalSourceBoundary) sourceBoundary.getProxy()));
      ExportJobApprovalStore.ExpiryCandidate candidate = new TransactionTemplate(sessionTransactionManager).execute(status -> {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
        ExportJobApprovalStore.ExpiryCandidate locked =
            sessionStore.lockExpiryCandidate(tenant, id).orElseThrow();
        assertThat(locked.due()).isTrue();
        assertThat(sessionExpiry.expireIfDue(tenant, id)).isTrue();
        return locked;
      });
      assertThat(auditDetail(session, tenant, id))
          .contains("validUntil=" + candidate.validUntil())
          .contains("decidedAt=" + candidate.decidedAt());
      assertThat(epochMicros(session, id, "approval_decided_at")).isEqualTo(epochMicros(candidate.decidedAt()));
      assertThat(epochMicros(session, id, "approval_valid_until")).isEqualTo(epochMicros(candidate.validUntil()));
      assertThat(readApproval(session, id, "approval_expired_at"))
          .isEqualTo(jdbcInstant(id, "approval_expired_at"));
      assertThat(countExpiryAudit(session, tenant, id)).isEqualTo(1);
    }
  }

  @Test
  void sharedExpiryPredicatesAtExactDbNowRejectWrongOperators() {
    String column = "boundary.approval_valid_until";
    String claimable = approvalSql.claimablePredicate(column);
    String expiryDue = approvalSql.expiryDuePredicate(column);
    assertThat(boundary(claimable, expiryDue)).isEqualTo(new Boundary(0, 1));

    String wrongClaim = replaceOnce(claimable,
        column + ">CURRENT_TIMESTAMP(6)", column + ">=CURRENT_TIMESTAMP(6)");
    assertThat(boundary(wrongClaim, expiryDue)).isEqualTo(new Boundary(1, 1));
    String wrongExpiry = replaceOnce(expiryDue,
        column + "<=CURRENT_TIMESTAMP(6)", column + "<CURRENT_TIMESTAMP(6)");
    assertThat(boundary(claimable, wrongExpiry)).isEqualTo(new Boundary(0, 0));
    assertThat(approvalSql.lockExpiryCandidateSql()).contains("FOR UPDATE")
        .contains(approvalSql.expiryDuePredicate("approval_valid_until"));
  }

  @Test
  void expiredPendingRunTerminalizesWithOneAudit() {
    long id = insert("PENDING", "APPROVED", -3600);
    long tenant = tenant(id);
    TenantContext.set(tenant);
    assertThat(jobs.claim(tenant, id, Instant.now())).isZero();

    ExportJob result = service.run(id);

    assertThat(result.getStatus()).isEqualTo("REJECTED");
    assertTerminal(id, "PENDING");
    verify(expiry).expireIfDue(tenant, id);
  }

  @Test
  void expiredFailedExplicitRunRetryTerminalizesWithOneAudit() {
    long id = insert("FAILED", "APPROVED", -3600);
    long tenant = tenant(id);
    TenantContext.set(tenant);

    ExportJob result = service.run(id);

    assertThat(result.getStatus()).isEqualTo("REJECTED");
    assertTerminal(id, "FAILED");
    verify(expiry).expireIfDue(tenant, id);
  }

  @Test
  void concurrentExpiryHasOneRealWinnerAndOneAudit() throws Exception {
    long id = insert("FAILED", "APPROVED", -3600);
    long tenant = tenant(id);
    CountDownLatch firstUpdated = new CountDownLatch(1);
    CountDownLatch secondLockStarted = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    AtomicLong firstConnection = new AtomicLong(-1);
    AtomicLong secondConnection = new AtomicLong(-1);
    AtomicInteger successfulWrites = new AtomicInteger();
    observeRaceConnections(tenant, id, firstConnection, secondConnection, secondLockStarted);
    doAnswer(invocation -> {
      int updated = (int) invocation.callRealMethod();
      if ("expiry-first".equals(Thread.currentThread().getName())) {
        assertThat(updated).isEqualTo(1);
        successfulWrites.incrementAndGet();
        firstUpdated.countDown();
        await(releaseFirst);
      }
      return updated;
    }).when(approvals).expireExpired(tenant, id);
    ExecutorService pool = namedPool("expiry-first", "expiry-second");
    Future<Boolean> first = null;
    Future<Boolean> second = null;
    try (Connection independent = openConnection()) {
      first = pool.submit(() -> withTenant(tenant, () -> expiry.expireIfDue(tenant, id)));
      await(firstUpdated, first);
      second = pool.submit(() -> withTenant(tenant, () -> expiry.expireIfDue(tenant, id)));
      await(secondLockStarted, second);
      awaitLockWait(independent, firstConnection.get(), secondConnection.get(),
          "SELECT status,approval_state,query_key%FOR UPDATE");
      releaseFirst.countDown();
      assertThat(result(first, "first expiry")).isTrue();
      assertThat(result(second, "second expiry")).isFalse();
    } finally {
      releaseFirst.countDown();
      stopPool(pool, first, second);
    }
    assertThat(successfulWrites).hasValue(1);
    assertTerminal(id, "FAILED");
  }

  @Test
  void expiryUsesOneManagedConnectionAndAuditFailureRollsBack() throws Exception {
    long id = insert("PENDING", "APPROVED", -3600);
    long tenant = tenant(id);
    observeTransactionConnection();
    assertNoCallerTransaction();
    assertThat(expiry.expireIfDue(tenant, id)).isTrue();
    assertObservedTransaction();
    try (Connection independent = openConnection()) {
      assertThat(readString(independent, tenant, id, "status")).isEqualTo("REJECTED");
      assertThat(readString(independent, tenant, id, "approval_state")).isEqualTo("EXPIRED");
      assertThat(countExpiryAudit(independent, tenant, id)).isEqualTo(1);
    }

    long rollback = insert("FAILED", "APPROVED", -3600);
    Map<String, Object> before = timesAndState(rollback);
    observer.reset();
    doAnswer(invocation -> {
      observer.recordConnection(dataSource, "audit");
      throw new IllegalStateException("mysql-expiry-audit-rollback");
    }).when(audit).record(eq(LegacyExportApprovalExpiryService.OPERATOR),
        eq(LegacyExportApprovalExpiryService.ACTION), anyString(), anyString());
    assertNoCallerTransaction();
    assertThatThrownBy(() -> expiry.expireIfDue(tenant, rollback))
        .hasMessage("mysql-expiry-audit-rollback");
    assertObservedTransaction();
    assertThat(timesAndState(rollback)).isEqualTo(before);
    assertThat(expiryAuditCount(rollback)).isZero();
  }

  @ParameterizedTest(name = "{0} claim waits for real expiry transaction")
  @ValueSource(strings = {"PENDING", "FAILED"})
  void pendingOrFailedClaimWaitsBehindExpiryAndReturnsRealZero(String initialStatus) throws Exception {
    long id = insert(initialStatus, "APPROVED", -3600);
    long tenant = tenant(id);
    CountDownLatch expiryLocked = new CountDownLatch(1);
    CountDownLatch releaseExpiry = new CountDownLatch(1);
    CountDownLatch claimStarted = new CountDownLatch(1);
    AtomicLong expiryConnection = new AtomicLong(-1);
    AtomicLong claimConnection = new AtomicLong(-1);
    doAnswer(invocation -> {
      expiryConnection.set(observer.managedConnectionId(dataSource));
      Optional<?> locked = (Optional<?>) invocation.callRealMethod();
      ExportJobApprovalStore.ExpiryCandidate candidate =
          (ExportJobApprovalStore.ExpiryCandidate) locked.orElseThrow();
      assertThat(candidate.status()).isEqualTo(initialStatus);
      assertThat(candidate.approvalState()).isEqualTo("APPROVED");
      assertThat(candidate.due()).isTrue();
      expiryLocked.countDown();
      await(releaseExpiry);
      return locked;
    }).when(approvals).lockExpiryCandidate(tenant, id);
    ExecutorService pool = namedPool("expiry-run", "retry-claim");
    Future<ExportJob> running = null;
    Future<Integer> claim = null;
    try (Connection independent = openConnection()) {
      running = pool.submit(() -> withTenant(tenant, () -> service.run(id)));
      await(expiryLocked, running);
      claim = pool.submit(() -> withTenant(tenant, () -> claimInTransaction(tenant, id,
          claimConnection, claimStarted)));
      await(claimStarted, claim);
      awaitLockWait(independent, expiryConnection.get(), claimConnection.get(),
          "UPDATE export_jobs SET status='RUNNING'%");
      releaseExpiry.countDown();
      assertThat(result(running, initialStatus + " run/expiry").getStatus()).isEqualTo("REJECTED");
      assertThat(result(claim, initialStatus + " retry claim")).isZero();
    } finally {
      releaseExpiry.countDown();
      stopPool(pool, running, claim);
    }
    assertTerminal(id, initialStatus);
  }

  @Test
  void successfulClaimIsVisibleToIndependentRrConnection() throws Exception {
    org.mockito.Mockito.doReturn(LegacyExportExecutionSubjectService.Decision.ALLOWED)
        .when(subject).review(any(), any(), any(), any());
    long id = insert("PENDING", "APPROVED", 3600);
    long tenant = tenant(id);
    jdbc.update("UPDATE export_jobs SET query_key='legacy-export',query_json=? WHERE id=?",
        "{\"_exportFields\":[\"action\"],\"_sourceRef\":\"audit-logs\"}", id);
    stubRealExportQuery(tenant);
    CountDownLatch executing = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean transactionDuringExecution = new AtomicBoolean(true);
    doAnswer(invocation -> {
      transactionDuringExecution.set(TransactionSynchronizationManager.isActualTransactionActive());
      executing.countDown();
      await(release);
      return invocation.callRealMethod();
    }).when(queries).runResolved(
        org.mockito.ArgumentMatchers.any(ResolvedDefinition.class), eq(tenant),
        org.mockito.ArgumentMatchers.any(LegacyArtifactScope.class),
        org.mockito.ArgumentMatchers.any());
    ExecutorService pool = namedPool("successful-export");
    Future<ExportJob> running = pool.submit(() -> withTenant(tenant, () -> service.run(id)));
    try (Connection independent = openConnection()) {
      await(executing, running);
      assertThat(readString(independent, tenant, id, "status")).isEqualTo("RUNNING");
      assertThat(transactionDuringExecution).isFalse();
      verify(expiry, never()).expireIfDue(anyLong(), anyLong());
    } finally {
      release.countDown();
      try {
        assertThat(result(running, "successful export").getStatus()).isEqualTo("SUCCEEDED");
      } finally {
        stopPool(pool, running);
      }
    }
    assertThat(state(id, "status")).isEqualTo("SUCCEEDED");
    assertThat(expiry.expireIfDue(tenant, id)).isFalse();
    assertThat(expiryAuditCount(id)).isZero();
  }

  private void observeRaceConnections(long tenant, long id, AtomicLong first,
      AtomicLong second, CountDownLatch secondStarted) {
    doAnswer(invocation -> {
      long connection = observer.managedConnectionId(dataSource);
      if ("expiry-first".equals(Thread.currentThread().getName())) {
        first.set(connection);
      } else {
        second.set(connection);
        secondStarted.countDown();
      }
      return invocation.callRealMethod();
    }).when(approvals).lockExpiryCandidate(tenant, id);
  }

  private int claimInTransaction(long tenant, long id, AtomicLong connection,
      CountDownLatch started) {
    Integer claimed = new TransactionTemplate(transactionManager).execute(status -> {
      connection.set(observer.managedConnectionId(dataSource));
      started.countDown();
      return jobs.claim(tenant, id, Instant.now());
    });
    assertThat(claimed).isNotNull();
    return claimed;
  }

  private void observeTransactionConnection() {
    doAnswer(invocation -> {
      observer.recordConnection(dataSource, "lock");
      return invocation.callRealMethod();
    }).when(approvals).lockExpiryCandidate(anyLong(), anyLong());
    doAnswer(invocation -> {
      observer.recordConnection(dataSource, "update");
      return invocation.callRealMethod();
    }).when(approvals).expireExpired(anyLong(), anyLong());
    doAnswer(invocation -> {
      observer.recordConnection(dataSource, "audit");
      return invocation.callRealMethod();
    }).when(audit).record(eq(LegacyExportApprovalExpiryService.OPERATOR),
        eq(LegacyExportApprovalExpiryService.ACTION), anyString(), anyString());
  }

  private void assertObservedTransaction() {
    assertThat(observer.sqlPhases()).containsExactly("lock", "update", "audit");
    assertThat(observer.sameManagedConnection()).isTrue();
    assertThat(observer.autoCommitSeen()).isFalse();
  }

  private void assertNoCallerTransaction() {
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    assertThat(TransactionSynchronizationManager.isSynchronizationActive()).isFalse();
    assertThat(TransactionSynchronizationManager.getResource(dataSource)).isNull();
  }

  private void stubRealExportQuery(long tenant) {
    QueryDefinition definition = new QueryDefinition();
    definition.setId(10L);
    definition.setTenantId(tenant);
    definition.setQueryKey("legacy-export");
    definition.setSourceRef("audit-logs");
    definition.setSourceKind("JPA");
    definition.setStatus("PUBLISHED");
    definition.setExportAllowed(true);
    definition.setDefinitionJson("{}");
    doReturn(definition).when(queries).definition("legacy-export");
    org.mockito.Mockito.lenient()
        .doReturn(List.of("action"))
        .when(queries)
        .selectedFields(org.mockito.ArgumentMatchers.any(ResolvedDefinition.class));
    org.mockito.Mockito.lenient().when(fieldPolicies.exportableFields("audit-logs", List.of("action")))
        .thenReturn(Set.of("action"));
    org.mockito.Mockito.lenient().when(fieldPolicies.decide(anyString(), anyString(), any()))
        .thenReturn(new FieldPolicyService.Decision(true, false, null, null));
  }

  private void assertDecision(long id, boolean approve) {
    Map<String, Object> row = jdbc.queryForMap("SELECT status,approval_state,approval_decided_at,"
        + "approval_valid_until,approval_expired_at FROM export_jobs WHERE id=?", id);
    assertThat(row.get("STATUS")).isEqualTo(approve ? "PENDING" : "REJECTED");
    assertThat(row.get("APPROVAL_STATE")).isEqualTo(approve ? "APPROVED" : "REJECTED");
    assertThat(row.get("APPROVAL_DECIDED_AT")).isNotNull();
    assertThat(row.get("APPROVAL_VALID_UNTIL")).isNotNull();
    assertThat(row.get("APPROVAL_EXPIRED_AT")).isNull();
    assertThat(jdbc.queryForObject("SELECT TIMESTAMPDIFF(SECOND,approval_decided_at,"
        + "approval_valid_until) FROM export_jobs WHERE id=?", Long.class, id)).isEqualTo(3600L);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM export_jobs WHERE id=? "
        + "AND approval_decided_at<=CURRENT_TIMESTAMP(6) AND approval_decided_at>="
        + "DATE_ADD(CURRENT_TIMESTAMP(6),INTERVAL -60 SECOND)", Integer.class, id)).isEqualTo(1);
    long decidedEpoch = epochSeconds(id, "approval_decided_at");
    long databaseEpoch = jdbc.queryForObject("SELECT FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(6)))",
        Long.class);
    assertThat(decidedEpoch).isBetween(databaseEpoch - 2, databaseEpoch);
    assertThat(epochSeconds(id, "approval_valid_until") - decidedEpoch).isEqualTo(3600);
  }

  private void assertNullableTimestamp(String column) {
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
        + "WHERE table_schema=? AND table_name='export_jobs' AND column_name=? "
        + "AND data_type='timestamp' AND datetime_precision=6 AND is_nullable='YES' "
        + "AND column_default IS NULL", Integer.class, schema, column)).isEqualTo(1);
  }

  private void executeDecision(Connection connection, long id, boolean approve) throws Exception {
    JdbcTemplate session = new JdbcTemplate(connectionDataSource(connection));
    ExportJobApprovalSql sessionSql = new ExportJobApprovalSql(session,
        entityManagerFactory, new LegacyExportApprovalValidityConfig("3600"));
    if (sessionSql.decide(tenant(id), id, "session-approver", approve) != 1) {
      throw new AssertionError("session decision did not win its first CAS");
    }
  }

  private int executeClaim(Connection connection, long id) {
    JdbcTemplate session = new JdbcTemplate(connectionDataSource(connection));
    return new ExportJobApprovalSql(session, entityManagerFactory,
        new LegacyExportApprovalValidityConfig("3600")).claim(tenant(id), id);
  }

  private ExportJobApprovalStore sessionApprovalStore(Connection connection) {
    JdbcTemplate session = new JdbcTemplate(connectionDataSource(connection));
    return new ExportJobApprovalStore(session, new ExportJobApprovalSql(session,
        entityManagerFactory, new LegacyExportApprovalValidityConfig("3600")));
  }

  private ExportJob readJpaOnSession(Connection connection, long tenant, long id) {
    org.hibernate.SessionFactory factory = entityManagerFactory.unwrap(org.hibernate.SessionFactory.class);
    try (org.hibernate.Session session = factory.withOptions().connection(connection).openSession()) {
      return session.createQuery("select j from ExportJob j where j.tenantId=:tenant and j.id=:id",
          ExportJob.class).setParameter("tenant", tenant).setParameter("id", id).getSingleResult();
    }
  }

  private static Instant readApproval(Connection connection, long id, String column) throws Exception {
    JdbcTemplate template = new JdbcTemplate(connectionDataSource(connection));
    return template.queryForObject("SELECT " + column + " FROM export_jobs WHERE id=?",
        (result, row) -> new com.gmweb.model.ApprovalInstantJdbcType().read(result, column,
            new org.hibernate.dialect.MySQLDialect()), id);
  }

  private void setDeadlineByUtcEpoch(long id, long epoch) {
    jdbc.update("UPDATE export_jobs SET status='PENDING',approval_state='APPROVED',"
        + "approval_valid_until=FROM_UNIXTIME(?) WHERE id=?", epoch, id);
    assertThat(epochSeconds(id, "approval_valid_until")).isEqualTo(epoch);
  }

  private Instant jdbcInstant(long id, String column) {
    return jdbc.queryForObject("SELECT " + column + " FROM export_jobs WHERE id=?",
        (result, row) -> approvalSql.approvalInstant(result, column), id);
  }

  private Boundary boundary(String claimable, String expiryDue) {
    String sql = "WITH boundary AS (SELECT CURRENT_TIMESTAMP(6) AS approval_valid_until) SELECT "
        + "CASE WHEN " + claimable + " THEN 1 ELSE 0 END AS claimable,"
        + "CASE WHEN " + expiryDue + " THEN 1 ELSE 0 END AS expired FROM boundary";
    return jdbc.queryForObject(sql,
        (result, ignored) -> new Boundary(result.getInt("claimable"), result.getInt("expired")));
  }

  private static String replaceOnce(String source, String target, String replacement) {
    int first = source.indexOf(target);
    assertThat(first).as("exact comparison target").isGreaterThanOrEqualTo(0);
    assertThat(source.indexOf(target, first + target.length())).isEqualTo(-1);
    return source.substring(0, first) + replacement + source.substring(first + target.length());
  }

  private long insert(String status, String approvalState, Integer offsetSeconds) {
    long tenant = defaultTenant();
    jdbc.update("INSERT INTO export_jobs(tenant_id,query_key,query_json,format,status,"
        + "requested_by,approval_state,approval_decided_at,approval_valid_until,created_at,updated_at)"
        + " VALUES(?,'legacy','{}','CSV',?,'owner',?,CURRENT_TIMESTAMP(6),"
        + (offsetSeconds == null ? "NULL" : "DATE_ADD(CURRENT_TIMESTAMP(6),INTERVAL ? SECOND)")
        + ",CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",
        offsetSeconds == null
            ? new Object[] {tenant, status, approvalState}
            : new Object[] {tenant, status, approvalState, offsetSeconds});
    return jdbc.queryForObject("SELECT MAX(id) FROM export_jobs WHERE tenant_id=?",
        Long.class, tenant);
  }

  private long epochMicros(long id, String column) {
    return epochMicros(jdbcInstant(id, column));
  }

  private static long epochMicros(Instant instant) {
    return instant.getEpochSecond() * 1_000_000 + instant.getNano() / 1_000;
  }

  private long epochSeconds(long id, String column) {
    return jdbc.queryForObject("SELECT FLOOR(UNIX_TIMESTAMP(" + column
        + ")) FROM export_jobs WHERE id=?", Long.class, id);
  }

  private long defaultTenant() {
    Long tenant = jdbc.queryForObject("SELECT MIN(id) FROM tenants", Long.class);
    assertThat(tenant).as("real migration fixture must provide a tenant").isNotNull();
    return tenant;
  }

  private long tenant(long id) {
    return jdbc.queryForObject("SELECT tenant_id FROM export_jobs WHERE id=?", Long.class, id);
  }

  private String state(long id, String column) {
    return jdbc.queryForObject("SELECT " + column + " FROM export_jobs WHERE id=?",
        String.class, id);
  }

  private Timestamp timestamp(long id, String column) {
    return jdbc.queryForObject("SELECT " + column + " FROM export_jobs WHERE id=?",
        Timestamp.class, id);
  }

  private Map<String, Object> timesAndState(long id) {
    return jdbc.queryForMap("SELECT status,approval_state,approval_decided_at,approval_valid_until,"
        + "approval_expired_at,updated_at FROM export_jobs WHERE id=?", id);
  }

  private void assertTerminal(long id, String fromStatus) {
    long tenant = tenant(id);
    assertThat(state(id, "status")).isEqualTo("REJECTED");
    assertThat(state(id, "approval_state")).isEqualTo("EXPIRED");
    assertThat(timestamp(id, "approval_expired_at")).isNotNull();
    assertThat(jdbc.queryForObject("SELECT approval_expired_at>=DATE_ADD(approval_valid_until,"
        + "INTERVAL -2 SECOND) AND approval_expired_at<=CURRENT_TIMESTAMP(6) FROM export_jobs WHERE id=?",
        Boolean.class, id)).isTrue();
    assertThat(expiryAuditCount(id)).isEqualTo(1);
    Map<String, Object> event = jdbc.queryForMap("SELECT tenant_id,operator,action,detail "
        + "FROM audit_logs WHERE tenant_id=? AND action=? AND detail LIKE ?", tenant,
        LegacyExportApprovalExpiryService.ACTION, "exportJobId=" + id + ",%");
    assertThat(((Number) event.get("TENANT_ID")).longValue()).isEqualTo(tenant);
    assertThat(event.get("OPERATOR")).isEqualTo(LegacyExportApprovalExpiryService.OPERATOR);
    assertThat((String) event.get("DETAIL")).contains("exportJobId=" + id)
        .contains("fromStatus=" + fromStatus).contains("validUntil=").contains("decidedAt=");
  }

  private int expiryAuditCount(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE tenant_id=? AND action=? "
        + "AND detail LIKE ?", Integer.class, tenant(id), LegacyExportApprovalExpiryService.ACTION,
        "exportJobId=" + id + ",%");
  }

  private static String scenarioUrl(String scenario, String sessionZone) {
    String url = testUrl().replace("sessionVariables=time_zone='%2B00:00'",
        "sessionVariables=time_zone='" + urlZone(sessionZone) + "'");
    url = url.replace("forceConnectionTimeZoneToSession=true&", "");
    return scenario.startsWith("default-local-") ? url.replace("connectionTimeZone=UTC&", "") : url;
  }

  private static String testUrl() {
    return adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + schema + "$2")
        + (adminUrl.contains("?") ? "&" : "?")
        + "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
        + "&sessionVariables=time_zone='%2B00:00'";
  }

  private Map<String, Long> approvalEpochMicros(long id) throws Exception {
    try (Connection connection = openConnection()) {
      Map<String, Long> epochs = new LinkedHashMap<>();
      for (String column : List.of("approval_decided_at", "approval_valid_until", "approval_expired_at")) {
        Long micros = queryNullableEpochMicros(connection, id, column);
        if (micros != null) epochs.put(column, micros);
      }
      return epochs;
    }
  }

  private static Long queryNullableEpochMicros(Connection connection, long id, String column)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT CAST(ROUND(UNIX_TIMESTAMP(" + column + ")*1000000) AS SIGNED)"
            + " FROM export_jobs WHERE id=?")) {
      query.setLong(1, id);
      try (ResultSet result = query.executeQuery()) {
        assertThat(result.next()).isTrue();
        long micros = result.getLong(1);
        return result.wasNull() ? null : micros;
      }
    }
  }

  private void assertApprovalInstants(ExportJob job, Map<String, Long> before, Long expiredAtMicros) {
    assertEpochMicros(job.getApprovalDecidedAt(), before.get("approval_decided_at"));
    assertEpochMicros(job.getApprovalValidUntil(), before.get("approval_valid_until"));
    assertEpochMicros(job.getApprovalExpiredAt(), expiredAtMicros);
    assertThat(json.valueToTree(job).path("approvalDecidedAt").asText())
        .isEqualTo(iso(job.getApprovalDecidedAt()));
    assertThat(json.valueToTree(job).path("approvalValidUntil").asText())
        .isEqualTo(iso(job.getApprovalValidUntil()));
    if (expiredAtMicros == null) {
      assertThat(json.valueToTree(job).path("approvalExpiredAt").isNull()).isTrue();
    } else {
      assertThat(json.valueToTree(job).path("approvalExpiredAt").asText())
          .isEqualTo(iso(job.getApprovalExpiredAt()));
    }
  }

  private static void assertEpochMicros(Instant actual, Long expectedMicros) {
    if (expectedMicros == null) {
      assertThat(actual).isNull();
    } else {
      assertThat(Math.addExact(Math.multiplyExact(actual.getEpochSecond(), 1_000_000L),
          actual.getNano() / 1_000L)).isEqualTo(expectedMicros);
    }
  }

  private static String iso(Instant instant) {
    return instant.truncatedTo(ChronoUnit.MICROS).toString();
  }

  private static Instant instant(long micros) {
    return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
        Math.floorMod(micros, 1_000_000L) * 1_000L);
  }

  private static SingleConnectionDataSource connectionDataSource(Connection connection) {
    return new SingleConnectionDataSource(connection, true);
  }

  private static Connection openConnection() throws Exception {
    Connection connection = DriverManager.getConnection(testUrl(), adminUser, adminPassword);
    try {
      try (Statement statement = connection.createStatement()) {
        statement.execute("SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ");
      }
      try (Statement statement = connection.createStatement();
          ResultSet result = statement.executeQuery(
              "SELECT @@transaction_isolation,@@session.time_zone")) {
        if (!result.next()) throw new AssertionError("missing independent MySQL session metadata");
        if (!"REPEATABLE-READ".equals(result.getString(1))) {
          throw new AssertionError("independent connection is not REPEATABLE READ");
        }
        if (!"+00:00".equals(result.getString(2))) {
          throw new AssertionError("independent connection is not UTC");
        }
      }
      return connection;
    } catch (Exception | Error failure) {
      try {
        connection.close();
      } catch (SQLException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  private static Connection openZoneConnection(String zone) throws Exception {
    String url = testUrl().replace("connectionTimeZone=UTC", "connectionTimeZone=" + urlZone(zone))
        .replace("time_zone='%2B00:00'", "time_zone='" + urlZone(zone) + "'");
    return openZoneConnection(zone, url);
  }

  private static Connection openZoneConnection(String zone, String url) throws Exception {
    Connection connection = DriverManager.getConnection(url, adminUser, adminPassword);
    try {
      try (Statement statement = connection.createStatement()) {
        statement.execute("SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ");
        statement.setQueryTimeout(TIMEOUT_SECONDS);
        try (ResultSet result = statement.executeQuery("SELECT @@session.time_zone")) {
          assertThat(result.next()).isTrue();
          assertThat(result.getString(1)).isEqualTo(zone);
        }
      }
      return connection;
    } catch (Exception | Error failure) {
      try {
        connection.close();
      } catch (SQLException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  private static long epochSeconds(Connection connection, long id, String column) throws Exception {
    return queryLong(connection, "SELECT FLOOR(UNIX_TIMESTAMP(" + column
        + ")) FROM export_jobs WHERE id=" + id);
  }

  private static long epochMicros(Connection connection, long id, String column) throws Exception {
    return queryLong(connection, "SELECT CAST(ROUND(UNIX_TIMESTAMP(" + column
        + ")*1000000) AS SIGNED) FROM export_jobs WHERE id=" + id);
  }

  private static long queryLong(Connection connection, String sql) throws Exception {
    try (Statement query = connection.createStatement(); ResultSet result = query.executeQuery(sql)) {
      assertThat(result.next()).isTrue();
      return result.getLong(1);
    }
  }

  private static String queryString(Connection connection, String sql) throws SQLException {
    try (Statement query = connection.createStatement(); ResultSet result = query.executeQuery(sql)) {
      assertThat(result.next()).isTrue();
      return result.getString(1);
    }
  }

  private static String urlZone(String zone) {
    return java.net.URLEncoder.encode(zone, java.nio.charset.StandardCharsets.UTF_8);
  }

  private static String auditDetail(Connection connection, long tenant, long id) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT detail FROM audit_logs WHERE tenant_id=? AND action=? AND detail LIKE ?")) {
      query.setLong(1, tenant);
      query.setString(2, LegacyExportApprovalExpiryService.ACTION);
      query.setString(3, "exportJobId=" + id + ",%");
      try (ResultSet result = query.executeQuery()) {
        assertThat(result.next()).isTrue();
        String detail = result.getString(1);
        assertThat(result.next()).isFalse();
        return detail;
      }
    }
  }

  private static String readString(Connection connection, long tenant, long id, String column)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT " + column + " FROM export_jobs WHERE tenant_id=? AND id=?")) {
      query.setLong(1, tenant);
      query.setLong(2, id);
      try (ResultSet result = query.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getString(1);
      }
    }
  }

  private static int countExpiryAudit(Connection connection, long tenant, long id)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement("SELECT COUNT(*) FROM audit_logs "
        + "WHERE tenant_id=? AND action=? AND detail LIKE ?")) {
      query.setLong(1, tenant);
      query.setString(2, LegacyExportApprovalExpiryService.ACTION);
      query.setString(3, "exportJobId=" + id + ",%");
      try (ResultSet result = query.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getInt(1);
      }
    }
  }

  private static void awaitLockWait(Connection observer, long blocker, long waiter,
      String statementPattern) throws Exception {
    assertThat(blocker).isPositive();
    assertThat(waiter).isPositive().isNotEqualTo(blocker);
    String sql = "SELECT rt.processlist_id,bt.processlist_id,r.object_name,r.lock_mode "
        + "FROM performance_schema.data_lock_waits w "
        + "JOIN performance_schema.data_locks r ON w.requesting_engine_lock_id=r.engine_lock_id "
        + "JOIN performance_schema.data_locks b ON w.blocking_engine_lock_id=b.engine_lock_id "
        + "JOIN performance_schema.threads rt ON rt.thread_id=r.thread_id "
        + "JOIN performance_schema.threads bt ON bt.thread_id=b.thread_id "
        + "WHERE bt.processlist_id=? AND rt.processlist_id=? AND r.object_schema=? "
        + "AND r.object_name='export_jobs' AND r.lock_type='RECORD' "
        + "AND (SELECT e.sql_text FROM performance_schema.events_statements_current e "
        + "WHERE e.thread_id=r.thread_id) LIKE ?";
    ScheduledExecutorService watcher = Executors.newSingleThreadScheduledExecutor();
    record LockWait(long waiterId, long blockerId, String table, String lockMode) {}
    CompletableFuture<LockWait> hit = new CompletableFuture<>();
    AtomicBoolean stopped = new AtomicBoolean();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
    Runnable poll = new Runnable() {
      @Override public void run() {
        if (stopped.get()) return;
        try (PreparedStatement query = observer.prepareStatement(sql)) {
          query.setQueryTimeout(5);
          query.setLong(1, blocker);
          query.setLong(2, waiter);
          query.setString(3, schema);
          query.setString(4, statementPattern);
          try (ResultSet result = query.executeQuery()) {
            if (result.next()) {
              stopped.set(true);
              hit.complete(new LockWait(result.getLong(1), result.getLong(2),
                  result.getString(3), result.getString(4)));
              return;
            }
          }
          if (System.nanoTime() >= deadline) {
            hit.completeExceptionally(new AssertionError("bounded MySQL record-lock wait expired"));
            return;
          }
          watcher.schedule(this, 50, TimeUnit.MILLISECONDS);
        } catch (Exception failure) {
          stopped.set(true);
          hit.completeExceptionally(failure);
        }
      }
    };
    watcher.execute(poll);
    try {
      LockWait wait = result(hit, "MySQL lock observer");
      assertThat(wait.waiterId()).isEqualTo(waiter);
      assertThat(wait.blockerId()).isEqualTo(blocker);
      assertThat(wait.table()).isEqualTo("export_jobs");
      assertThat(wait.lockMode()).isEqualTo("X,REC_NOT_GAP");
    } finally {
      stopped.set(true);
      watcher.shutdownNow();
      assertThat(watcher.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private static ExecutorService namedPool(String... names) {
    AtomicInteger sequence = new AtomicInteger();
    return Executors.newFixedThreadPool(names.length,
        task -> new Thread(task, names[sequence.getAndIncrement()]));
  }

  private static <T> T withTenant(long tenant, Supplier<T> call) {
    TenantContext.set(tenant);
    try {
      return call.get();
    } finally {
      TenantContext.clear();
    }
  }

  private static void stopPool(ExecutorService pool, Future<?>... workers) {
    try {
      for (Future<?> worker : workers) {
        if (worker != null && !worker.isDone()) worker.cancel(true);
      }
      pool.shutdownNow();
      assertThat(pool.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while stopping test workers", failure);
    }
  }

  private static <T> T result(Future<T> worker, String description) {
    try {
      return worker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (TimeoutException failure) {
      worker.cancel(true);
      throw new AssertionError(description + " exceeded " + TIMEOUT_SECONDS + " seconds", failure);
    } catch (ExecutionException failure) {
      throw new AssertionError(description + " failed: " + failure.getCause(), failure.getCause());
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted waiting for " + description, failure);
    }
  }

  private static void await(CountDownLatch latch, Future<?>... workers) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
    try {
      while (!latch.await(50, TimeUnit.MILLISECONDS)) {
        for (Future<?> worker : workers) {
          if (worker != null && worker.isDone()) {
            result(worker, "barrier worker");
            throw new AssertionError("barrier worker completed before releasing its latch");
          }
        }
        if (System.nanoTime() >= deadline) throw new AssertionError("bounded test latch timeout");
      }
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted at test latch", failure);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        throw new AssertionError("bounded worker release timeout");
      }
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted at worker release", failure);
    }
  }

  private record Boundary(int claimable, int expired) {}

  /** MySQL test-only connection observer; no production hook and no H2 SESSION_ID(). */
  private static final class MysqlExpiryObserver {
    private final java.util.ArrayList<Long> connectionIds = new java.util.ArrayList<>();
    private final java.util.ArrayList<String> phases = new java.util.ArrayList<>();
    private boolean autoCommitSeen;

    long managedConnectionId(DataSource source) {
      return sample(source, null);
    }

    void recordConnection(DataSource source, String phase) {
      sample(source, phase);
    }

    private long sample(DataSource source, String phase) {
      boolean active = TransactionSynchronizationManager.isActualTransactionActive();
      boolean synchronizedTx = TransactionSynchronizationManager.isSynchronizationActive();
      Connection connection = DataSourceUtils.getConnection(source);
      long id = -1;
      boolean autoCommit = true;
      String isolation = null;
      String timeZone = null;
      try {
        try (Statement statement = connection.createStatement()) {
          statement.execute("SET SESSION innodb_lock_wait_timeout=30");
        }
        autoCommit = connection.getAutoCommit();
        try (Statement statement = connection.createStatement();
            ResultSet result = statement.executeQuery(
                "SELECT CONNECTION_ID(),@@transaction_isolation,@@session.time_zone")) {
          if (result.next()) {
            id = result.getLong(1);
            isolation = result.getString(2);
            timeZone = result.getString(3);
          }
        }
      } catch (SQLException failure) {
        throw new IllegalStateException("MySQL managed-connection observation failed", failure);
      } finally {
        DataSourceUtils.releaseConnection(connection, source);
      }
      if (!active || !synchronizedTx) {
        throw new AssertionError("expiry SQL/audit must have an active synchronized transaction");
      }
      if (id < 0) throw new AssertionError("missing MySQL CONNECTION_ID()");
      if (autoCommit) throw new AssertionError("managed expiry connection must not auto-commit");
      if (!"REPEATABLE-READ".equals(isolation) || !"+00:00".equals(timeZone)) {
        throw new AssertionError("managed connection must be REPEATABLE READ and UTC");
      }
      if (phase != null) {
        synchronized (this) {
          phases.add(phase);
          connectionIds.add(id);
          autoCommitSeen |= autoCommit;
        }
      }
      return id;
    }

    synchronized List<String> sqlPhases() {
      return List.copyOf(phases);
    }

    synchronized boolean sameManagedConnection() {
      return connectionIds.size() == 3 && connectionIds.stream().distinct().count() == 1;
    }

    synchronized boolean autoCommitSeen() {
      return autoCommitSeen;
    }

    synchronized void reset() {
      phases.clear();
      connectionIds.clear();
      autoCommitSeen = false;
    }
  }
}
