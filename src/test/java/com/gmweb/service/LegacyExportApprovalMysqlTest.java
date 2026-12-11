package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ExportJob;
import com.gmweb.repo.ExportJobApprovalStore;
import com.gmweb.repo.ExportJobApprovalSql;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.security.TenantContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Single-process MySQL RR gate for LR-01 only; no cross-process/QG/LR-02 suite. */
@SpringBootTest(properties = {
    "spring.jpa.hibernate.ddl-auto=validate", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.platform.worker.fixed-delay-ms=3600000",
    "app.scheduler.fixed-delay-ms=3600000", "app.scheduler.recovery.enabled=false",
    "spring.task.scheduling.enabled=false", "spring.datasource.hikari.maximum-pool-size=12",
    "spring.datasource.hikari.connection-timeout=10000",
    "outbox.worker.fixed-delay-ms=3600000", "mail.scheduler.fixed-delay-ms=3600000"
})
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
class LegacyExportApprovalMysqlTest {
  private static String adminUrl;
  private static String adminUser;
  private static String adminPassword;
  private static String schema;
  @Autowired ExportJobService service;
  @Autowired ExportJobRepository jobs;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @Autowired PlatformTransactionManager transactionManager;
  @SpyBean ExportJobApprovalStore approvals;
  @SpyBean ExportJobApprovalSql approvalSql;
  @MockBean TaskScheduler taskScheduler;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    JsonNode descriptor = new ObjectMapper().readTree(
        Files.readString(Path.of(System.getenv("GM_PLATFORM_MYSQL"))));
    adminUrl = descriptor.path("url").asText();
    adminUser = descriptor.path("username").asText();
    adminPassword = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    schema = "h20_legacy_cas_d01_" + Long.toUnsignedString(System.nanoTime(), 36);
    try (Connection connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
        var statement = connection.createStatement()) {
      statement.executeUpdate("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4");
    }
    properties.add("spring.datasource.url", () -> testUrl());
    properties.add("spring.datasource.username", () -> adminUser);
    properties.add("spring.datasource.password", () -> adminPassword);
  }

  @BeforeEach
  void clean() {
    reset(approvals, approvalSql);
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM audit_logs");
    TenantContext.set(1L);
  }

  @AfterEach
  void clearContext() {
    reset(approvals, approvalSql);
    TenantContext.clear();
  }

  @AfterAll
  static void dropSchema() throws Exception {
    if (adminUrl == null) return;
    try (Connection connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
        var statement = connection.createStatement()) {
      statement.executeUpdate("DROP SCHEMA IF EXISTS `" + schema + "`");
    }
  }

  @ParameterizedTest(name = "RR current-read gate, winner approve={0}")
  @ValueSource(booleans = {true, false})
  void repeatableReadLoserSeesCommittedWinner(boolean winnerApprove) throws Exception {
    long id = pending(1L, "owner");
    CountDownLatch loserSnapshot = new CountDownLatch(1);
    CountDownLatch winnerCasDone = new CountDownLatch(1);
    CountDownLatch loserCasStarted = new CountDownLatch(1);
    CountDownLatch releaseWinner = new CountDownLatch(1);
    CountDownLatch releaseLoser = new CountDownLatch(1);
    AtomicBoolean oldSnapshot = new AtomicBoolean();
    AtomicLong winnerConnection = new AtomicLong(-1);
    AtomicLong loserConnection = new AtomicLong(-1);
    List<Future<Object>> futures = new ArrayList<>();
    doAnswer(invocation -> {
      if (invocation.getArgument(2).equals("loser")) {
        loserConnection.set(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class));
        loserCasStarted.countDown();
        return invocation.callRealMethod();
      }
      Object result = invocation.callRealMethod();
      winnerConnection.set(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class));
      // The real SQL returned one; hold the winning transaction before audit/commit.
      assertThat(result).isEqualTo(1);
      winnerCasDone.countDown();
      await(releaseWinner);
      return result;
    }).when(approvalSql).decide(eq(1L), eq(id), anyString(),
        org.mockito.ArgumentMatchers.anyBoolean());
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (Connection observer = DriverManager.getConnection(testUrl(), adminUser, adminPassword)) {
      Future<Object> loser = pool.submit(() -> decideWithSnapshot(id, !winnerApprove,
          loserSnapshot, releaseLoser, oldSnapshot));
      futures.add(loser);
      await(loserSnapshot, futures.toArray(Future[]::new));
      Future<Object> winner = pool.submit(() -> decide(id, winnerApprove, "winner"));
      futures.add(winner);
      await(winnerCasDone, winner);
      releaseLoser.countDown();
      await(loserCasStarted, winner);
      awaitLockWait(observer, winnerConnection.get(), loserConnection.get());
      releaseWinner.countDown();
      loser.get(30, TimeUnit.SECONDS);
      futures.get(1).get(30, TimeUnit.SECONDS);
      assertThat(oldSnapshot).as("RR ordinary read remains PENDING while FOR UPDATE classifies")
          .isTrue();
      assertThat(state(id, "status")).isEqualTo(winnerApprove ? "PENDING" : "REJECTED");
      assertThat(state(id, "approval_state")).isEqualTo(winnerApprove ? "APPROVED" : "REJECTED");
      assertThat(auditCount(id)).isEqualTo(1);
    } finally {
      releaseWinner.countDown();
      releaseLoser.countDown();
      for (Future<Object> future : futures) future.cancel(true);
      pool.shutdownNow();
      assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void migrationMappingAndRealAuditFailureAreAtomic() throws Exception {
    assertThat(jdbc.queryForObject("SELECT @@transaction_isolation", String.class))
        .isEqualTo("REPEATABLE-READ");
    assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("+00:00");
    Map<String, Object> column = jdbc.queryForMap("SELECT data_type,datetime_precision,"
        + "is_nullable,column_default FROM information_schema.columns WHERE table_schema=? "
        + "AND table_name='export_jobs' AND column_name='approval_decided_at'", schema);
    assertThat(column.get("DATA_TYPE")).isEqualTo("timestamp");
    assertThat(column.get("DATETIME_PRECISION")).isEqualTo(6L);
    assertThat(column.get("IS_NULLABLE")).isEqualTo("YES");
    assertThat(column.get("COLUMN_DEFAULT")).isNull();
    long historical = pending(1L, null);
    assertThat(jdbc.queryForObject("SELECT approval_decided_at FROM export_jobs WHERE id=?",
        Timestamp.class, historical)).isNull();
    TenantContext.set(1L);
    Instant before = Instant.now();
    ExportJob first = service.approve(historical, true, "winner");
    assertThat(first.getApprovalDecidedAt()).isBetween(before.minusSeconds(30), Instant.now());
    ExportJob mapped = jobs.findByTenantIdAndId(1L, historical).orElseThrow();
    assertThat(mapped.getApprovalDecidedAt()).isEqualTo(first.getApprovalDecidedAt());
    assertThat(jdbc.queryForObject("SELECT approval_decided_at FROM export_jobs WHERE id=?",
        Timestamp.class, historical).toInstant()).isEqualTo(first.getApprovalDecidedAt());
    assertThat(json.readTree(json.writeValueAsString(first)).path("approvalDecidedAt").asText())
        .startsWith(first.getApprovalDecidedAt().toString().substring(0, 19));
    jdbc.update("UPDATE export_jobs SET token_expires_at=approval_decided_at WHERE id=?", historical);
    jobs.flush();
    // Existing token_expires_at is TIMESTAMP(0); MySQL may round a fractional source second.
    assertThat(Duration.between(first.getApprovalDecidedAt(),
        jobs.findByTenantIdAndId(1L, historical).orElseThrow().getTokenExpiresAt()).abs())
        .isLessThan(Duration.ofSeconds(1));

    long rejected = pending(1L, "owner");
    TenantContext.set(1L);
    service.approve(rejected, false, "rejector");
    assertThat(state(rejected, "approval_decided_at")).isNotNull();
    long rollback = pending(1L, "owner");
    jdbc.execute("CREATE TRIGGER reject_legacy_decision_audit BEFORE INSERT ON audit_logs "
        + "FOR EACH ROW IF NEW.action='EXPORT_APPROVED' THEN "
        + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='legacy audit rollback probe'; END IF");
    try {
      TenantContext.set(1L);
      assertThatThrownBy(() -> service.approve(rollback, true, "winner"))
          .satisfies(failure -> {
            assertThat(failure).isInstanceOf(RuntimeException.class);
            Throwable cursor = failure;
            boolean triggerFailure = false;
            while (cursor != null) {
              if (String.valueOf(cursor.getMessage()).contains("legacy audit rollback probe")) {
                triggerFailure = true;
                break;
              }
              cursor = cursor.getCause();
            }
            assertThat(triggerFailure).as("real audit INSERT trigger is the first failure").isTrue();
          });
      Map<String, Object> current = jdbc.queryForMap("SELECT status,approval_state,approved_by,"
          + "approval_decided_at FROM export_jobs WHERE id=?", rollback);
      assertThat(current.toString()).contains("PENDING_APPROVAL").contains("PENDING");
      assertThat(current.get("APPROVED_BY")).isNull();
      assertThat(current.get("APPROVAL_DECIDED_AT")).isNull();
      assertThat(auditCount(rollback)).isZero();
    } finally {
      jdbc.execute("DROP TRIGGER IF EXISTS reject_legacy_decision_audit");
    }
  }

  private Object decideWithSnapshot(long id, boolean approve, CountDownLatch snapshot,
      CountDownLatch release, AtomicBoolean oldSnapshot) {
    TenantContext.set(1L);
    try {
      return new TransactionTemplate(transactionManager).execute(status -> {
        // The expected conflict must not be followed by an outer commit; retain RR reads until rollback.
        status.setRollbackOnly();
        assertThat(jdbc.queryForObject("SELECT @@transaction_isolation", String.class))
            .isEqualTo("REPEATABLE-READ");
        assertThat(state(id, "approval_state")).isEqualTo("PENDING");
        snapshot.countDown();
        await(release);
        assertThatThrownBy(() -> service.approve(id, approve, "loser"))
            .isInstanceOfSatisfying(LegacyExportApprovalException.class, failure ->
                assertThat(failure.reason()).isEqualTo(
                    LegacyExportApprovalException.Reason.CONFLICT));
        oldSnapshot.set("PENDING".equals(state(id, "approval_state")));
        return null;
      });
    } finally {
      TenantContext.clear();
    }
  }

  private Object decide(long id, boolean approve, String actor) {
    TenantContext.set(1L);
    try {
      return new TransactionTemplate(transactionManager)
          .execute(status -> service.approve(id, approve, actor));
    } finally {
      TenantContext.clear();
    }
  }

  private void awaitLockWait(Connection observer, long winnerConnection, long loserConnection)
      throws Exception {
    assertThat(winnerConnection).isPositive();
    assertThat(loserConnection).isPositive().isNotEqualTo(winnerConnection);
    java.util.concurrent.CompletableFuture<String> hit = new java.util.concurrent.CompletableFuture<>();
    String sql = "SELECT rt.processlist_id,bt.processlist_id,r.object_name,r.lock_mode "
        + "FROM performance_schema.data_lock_waits w "
          + "JOIN performance_schema.data_locks r ON w.requesting_engine_lock_id=r.engine_lock_id "
          + "JOIN performance_schema.data_locks b ON w.blocking_engine_lock_id=b.engine_lock_id "
          + "JOIN performance_schema.threads rt ON rt.thread_id=r.thread_id "
          + "JOIN performance_schema.threads bt ON bt.thread_id=b.thread_id "
          + "WHERE bt.processlist_id=? AND rt.processlist_id=? AND r.object_schema=? "
          + "AND r.object_name='export_jobs' AND r.lock_type='RECORD' "
          + "AND (SELECT e.sql_text FROM performance_schema.events_statements_current e "
          + "WHERE e.thread_id=r.thread_id) LIKE 'UPDATE export_jobs SET status=%'";
    java.util.concurrent.ScheduledExecutorService watcher =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
    Runnable read = new Runnable() {
      @Override public void run() {
        if (stop.get()) return;
        try (var query = observer.prepareStatement(sql)) {
          query.setQueryTimeout(5);
          query.setLong(1, winnerConnection);
          query.setLong(2, loserConnection);
          query.setString(3, schema);
          try (var result = query.executeQuery()) {
            if (result.next()) {
              stop.set(true);
              hit.complete(result.getString(1) + "->" + result.getString(2)
                  + "/" + result.getString(3) + "/" + result.getString(4));
              return;
            }
          }
          if (System.nanoTime() >= deadline) {
            hit.completeExceptionally(new AssertionError("Bounded MySQL lock observation expired"));
            return;
          }
          watcher.schedule(this, 50, TimeUnit.MILLISECONDS);
        } catch (Exception error) {
          stop.set(true);
          hit.completeExceptionally(error);
        }
      }
    };
    watcher.execute(read);
    try {
      assertThat(hit.get(35, TimeUnit.SECONDS)).contains(winnerConnection + "/export_jobs");
      assertThat(winnerConnection).isPositive();
    } finally {
      stop.set(true);
      observer.close();
      watcher.shutdownNow();
      assertThat(watcher.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private long pending(long tenant, String requester) {
    Instant now = Instant.now();
    jdbc.update("INSERT INTO export_jobs(tenant_id,query_key,query_json,format,status,"
        + "requested_by,approval_state,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?)",
        tenant, "legacy", "private", "CSV", "PENDING_APPROVAL", requester, "PENDING",
        Timestamp.from(now), Timestamp.from(now));
    return jdbc.queryForObject("SELECT MAX(id) FROM export_jobs", Long.class);
  }

  private String state(long id, String column) {
    return jdbc.queryForObject("SELECT " + column + " FROM export_jobs WHERE id=?",
        String.class, id);
  }

  private int auditCount(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action IN "
        + "('EXPORT_APPROVED','EXPORT_REJECTED') AND detail=?", Integer.class,
        "exportJobId=" + id);
  }

  private static String testUrl() {
    return adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + schema + "$2")
        + (adminUrl.contains("?") ? "&" : "?")
        + "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&sessionVariables=time_zone='%2B00:00'";
  }

  static void await(CountDownLatch latch, Future<?>... workers) {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    try {
      while (!latch.await(50, TimeUnit.MILLISECONDS)) {
        for (Future<?> worker : workers) {
          if (worker.isDone()) worker.get(1, TimeUnit.SECONDS);
        }
        if (System.nanoTime() >= deadline) throw new AssertionError("bounded latch timeout");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (java.util.concurrent.ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException failure) throw failure;
      if (cause instanceof Error failure) throw failure;
      throw new IllegalStateException(cause);
    } catch (java.util.concurrent.TimeoutException e) {
      throw new AssertionError("worker completion timed out before CAS barrier", e);
    }
  }
}
