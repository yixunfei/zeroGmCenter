package com.gmweb.repo;

import static com.gmweb.service.LegacyApprovalHint.Kind.*;
import static com.gmweb.service.LegacyApprovalHint.Outcome.*;
import static com.gmweb.service.LegacyApprovalObservationResult.Skip.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.service.*;
import java.nio.file.*;
import java.sql.DriverManager;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;

/** Requires this run's test-only descriptor; its isolated schema is intentionally retained. */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
class LegacyApprovalObservationMysqlTest {
  static LegacyApprovalObservationFixture f;
  @BeforeAll static void setup() throws Exception {
    String descriptor = System.getenv("GM_PLATFORM_MYSQL");
    assertThat(descriptor).as("run-specific MySQL descriptor required").isNotBlank();
    var d = new ObjectMapper().readTree(Files.readString(Path.of(descriptor)));
    String adminUrl = d.path("url").asText(), user = d.path("username").asText();
    String password = Files.readString(Path.of(d.path("passwordFile").asText())).trim();
    String schema = "H20_OBSERVE_D01_" + Long.toUnsignedString(System.nanoTime(), 36);
    try (var c = DriverManager.getConnection(adminUrl, user, password); var s = c.createStatement()) {
      s.execute("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
      System.out.println("MYSQL server=" + c.getMetaData().getDatabaseProductVersion()
          + " driver=" + c.getMetaData().getDriverVersion() + " retained_schema=" + schema);
    }
    String url = adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + schema + "$2")
        + (adminUrl.contains("?") ? "&" : "?")
        + "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    f = new LegacyApprovalObservationFixture(new DriverManagerDataSource(url, user, password), true);
  }
  @AfterAll static void close() { if (f != null) f.close(); }
  @BeforeEach void reset() { f.reset(); }

  @Test void tenantAmbiguityAndPhysicalStateMapping() {
    var pending = f.parent(APPROVAL_PENDING, SUBMITTED, 20L);
    assertThat(f.observer.observe(pending).observation().childStatus()).isEqualTo(LegacyApprovalEvent.Child.PENDING_APPROVAL);
    f.jdbc.update("INSERT INTO scheduled_job_runs VALUES(31,42,10,'SUBMITTED','EXPORT',20,NULL,0,0)");
    assertThat(f.observer.observe(pending).observation()).isNotNull();
    assertThat(f.observer.observe(new LegacyApprovalPendingObservation(42,30,10,20)).skip()).isEqualTo(ANCHOR_INVALID);
    f.jdbc.update("INSERT INTO scheduled_job_runs VALUES(32,41,10,'SUBMITTED','EXPORT',20,NULL,0,0)");
    assertThat(f.observer.observe(pending).skip()).isEqualTo(ANCHOR_INVALID);
    assertThat(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED)).skip()).isEqualTo(ANCHOR_INVALID);
    f.jdbc.update("DELETE FROM scheduled_job_runs WHERE id=32");
    f.jdbc.update("UPDATE scheduled_job_runs SET related_entity_type='export' WHERE id=30");
    assertThat(f.observer.observe(pending).skip()).isEqualTo(ANCHOR_INVALID);
    f.jdbc.update("UPDATE scheduled_job_runs SET related_entity_type='EXPORT',status='UNKNOWN' WHERE id=30");
    f.childState("REJECTED", "EXPIRED");
    var expired = f.observer.observe(f.child(APPROVAL_EXPIRED, EXPIRED)).observation();
    assertThat(expired.childStatus()).isEqualTo(LegacyApprovalEvent.Child.REJECTED);
    assertThat(expired.approvalState()).isEqualTo(LegacyApprovalEvent.Approval.EXPIRED);
    assertThat(f.observer.observe(f.child(LATE_CHILD_TERMINAL, EXPIRED)).observation()).isNotNull();
    f.childState("RUNNING", "APPROVED");
    assertThat(f.observer.observe(f.child(LATE_CHILD_TERMINAL, FAILED)).skip()).isEqualTo(PRECONDITION_NOT_MET);
    assertThat(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED)).observation().childStatus())
        .isEqualTo(LegacyApprovalEvent.Child.RUNNING);
  }

  @Test void committedChangeVisibleDespiteCallerRepeatableReadAndAfterCommitBinding() throws Exception {
    var outer = new TransactionTemplate(f.tx); outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    var pool = Executors.newSingleThreadExecutor();
    try {
      outer.executeWithoutResult(status -> {
        assertThat(f.jdbc.queryForObject("SELECT status FROM export_jobs WHERE id=20", String.class)).isEqualTo("PENDING_APPROVAL");
        try { pool.submit(() -> f.childState("RUNNING", "APPROVED")).get(10, TimeUnit.SECONDS); }
        catch (Exception e) { throw new AssertionError(e); }
        assertThat(f.jdbc.queryForObject("SELECT status FROM export_jobs WHERE id=20", String.class)).isEqualTo("PENDING_APPROVAL");
        assertThat(f.observer.observe(f.parent(APPROVAL_PENDING, SUBMITTED, 20L)).skip()).isEqualTo(PRECONDITION_NOT_MET);
        assertThat(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED)).observation().childStatus()).isEqualTo(LegacyApprovalEvent.Child.RUNNING);
        assertThat(f.freshReadOnly).isTrue();
      });
      var observed = new AtomicReference<LegacyApprovalObservationResult>();
      outer.executeWithoutResult(status -> {
        f.childState("SUCCEEDED", "APPROVED");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
          @Override public void afterCommit() { observed.set(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED))); }
        });
      });
      assertThat(observed.get().observation().childStatus()).isEqualTo(LegacyApprovalEvent.Child.SUCCEEDED);
    } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue(); }
  }
}
