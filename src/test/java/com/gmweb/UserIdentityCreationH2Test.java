package com.gmweb;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.security.TenantContext;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.service.AuditService;
import com.gmweb.service.AuthService;
import com.gmweb.service.UserService;
import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.h2.api.Trigger;
import org.hibernate.Session;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none", "app.scheduler.enabled=false",
    "app.scheduler.recovery.enabled=false", "app.data-platform.worker.enabled=false"})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@ExtendWith(OutputCaptureExtension.class)
class UserIdentityCreationH2Test {
  private static final String URL = "jdbc:h2:mem:create_d01_" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=10000";
  private static final String PASSWORD = UUID.randomUUID().toString();
  private static Connection keeper;
  private static final AtomicInteger USER_SESSION = new AtomicInteger();
  private static final AtomicInteger BINDING_SESSION = new AtomicInteger();
  private static final AtomicInteger AUDIT_SESSION = new AtomicInteger();
  private static final AtomicBoolean FAIL_BINDING = new AtomicBoolean();
  private static volatile CountDownLatch raceEntered;
  private static volatile CountDownLatch raceRelease;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws SQLException {
    keeper = DriverManager.getConnection(URL, "sa", "");
    Flyway.configure().dataSource(URL, "sa", "").locations("classpath:db/migration", "classpath:db/vendor/h2").load().migrate();
    try (Connection admin = DriverManager.getConnection(URL, "sa", ""); var sql = admin.createStatement()) {
      sql.execute("CREATE USER create_d01_runtime PASSWORD '" + PASSWORD + "'");
      sql.execute("GRANT SELECT, INSERT, UPDATE ON users TO create_d01_runtime");
      sql.execute("GRANT SELECT, INSERT ON business_user_identity TO create_d01_runtime");
      sql.execute("GRANT SELECT, INSERT ON business_user_incarnation_registry TO create_d01_runtime");
      sql.execute("GRANT SELECT, INSERT ON audit_logs TO create_d01_runtime");
      sql.execute("GRANT SELECT, UPDATE ON refresh_tokens TO create_d01_runtime");
      sql.execute("GRANT SELECT ON tenants TO create_d01_runtime");
      sql.execute("CREATE TRIGGER create_user_witness AFTER INSERT ON users FOR EACH ROW CALL 'com.gmweb.UserIdentityCreationH2Test$UserWitness'");
      sql.execute("CREATE TRIGGER create_binding_witness AFTER INSERT ON business_user_identity FOR EACH ROW CALL 'com.gmweb.UserIdentityCreationH2Test$BindingWitness'");
      sql.execute("CREATE TRIGGER create_race_gate BEFORE INSERT ON users FOR EACH ROW CALL 'com.gmweb.UserIdentityCreationH2Test$RaceGate'");
      sql.execute("CREATE TRIGGER create_audit_fail AFTER INSERT ON audit_logs FOR EACH ROW CALL 'com.gmweb.UserIdentityCreationH2Test$AuditFailure'");
    }
    properties.add("spring.datasource.url", () -> URL);
    properties.add("spring.datasource.username", () -> "create_d01_runtime");
    properties.add("spring.datasource.password", () -> PASSWORD);
  }

  @AfterAll static void closeKeeper() throws SQLException { if (keeper != null) keeper.close(); }

  @Autowired UserService users;
  @Autowired StartupUserCreation startup;
  @Autowired AuthService auth;
  @Autowired PasswordEncoder encoder;
  @Autowired JdbcTemplate jdbc;
  @Autowired ApplicationContext context;
  @Autowired PlatformTransactionManager manager;
  @Autowired EntityManager em;
  @Autowired AuditLogRepository logs;
  @SpyBean AuditService audit;
  @MockBean TaskScheduler scheduler;

  @AfterEach void clear() {
    TenantContext.clear();
    FAIL_BINDING.set(false);
    reset(audit);
  }

  @Test @Order(0)
  void startupFailureAndConfiguredTenant() throws Exception {
    FAIL_BINDING.set(true);
    assertEquals("User creation failed", assertThrows(IllegalStateException.class,
        () -> startup.bootstrap("bootstrap-failure", "a-strong-password", 1)).getMessage());
    assertEquals("User creation failed", assertThrows(IllegalStateException.class,
        () -> startup.demo("demo-password")).getMessage());
    FAIL_BINDING.set(false);
    assertEquals(0, count("users"));
    assertEquals(0, count("business_user_identity"));
    assertEquals(0, count("business_user_incarnation_registry"));
    assertEquals(0, count("audit_logs"));
    try (Connection admin = DriverManager.getConnection(URL, "sa", ""); var s = admin.createStatement()) {
      s.executeUpdate("INSERT INTO tenants(id,tenant_key,name) VALUES(2,'create-test-tenant','Create test tenant')");
    }
    startup.bootstrap("tenant-admin", "a-strong-password", 2);
    checkIdentity("tenant-admin");
    assertEquals(2L, jdbc.queryForObject("SELECT tenant_id FROM users WHERE username='tenant-admin'", Long.class));
    try (Connection admin = DriverManager.getConnection(URL, "sa", ""); var s = admin.createStatement()) {
      s.executeUpdate("DELETE FROM users WHERE username='tenant-admin'");
    }
  }

  @Test @Order(1)
  void startupRunnersAndLegacyControls() throws Exception {
    assertFalse(context.containsBean("bootstrapAdmin"));
    assertFalse(context.containsBean("seedDemoUser"));
    assertTrue(AopUtils.isAopProxy(startup));
    assertEquals(0, count("users"));
    assertThrows(IllegalStateException.class, () -> startup.bootstrap("admin", "short", 1));
    new InitialAdminBootstrap().bootstrapAdmin(startup, "first.admin", "a-strong-password", 1).run();
    checkIdentity("first.admin");
    startup.bootstrap("ignored", "short", 1);
    assertEquals(1, count("users"));

    try (Connection admin = DriverManager.getConnection(URL, "sa", ""); var sql = admin.prepareStatement(
        "INSERT INTO users(username,password,role,enabled,tenant_id) VALUES('operator',?,'OPERATOR',TRUE,1)")) {
      sql.setString(1, encoder.encode("legacy-pass")); sql.executeUpdate();
    }
    new DemoDataConfig().seedDemoUser(startup, "demo-password").run();
    assertEquals(0, identityCount("operator"));
    auth.authenticate("operator", "legacy-pass", null, encoder);
    TenantContext.set(1L);
    long legacy = id("operator");
    users.setRole("test", legacy, "viewer");
    assertEquals(0, identityCount("operator"));
    try (Connection admin = DriverManager.getConnection(URL, "sa", ""); var sql = admin.createStatement()) {
      sql.executeUpdate("DELETE FROM users WHERE username='operator'");
    }
    new DemoDataConfig().seedDemoUser(startup, "demo-password").run();
    checkIdentity("operator");
    int assigned = count("business_user_identity");
    startup.demo("other-password");
    assertEquals(assigned, count("business_user_identity"));
  }

  @Test @Order(2)
  void userServiceSuccessLoginAndOrdinaryUpdatesKeepIdentity() {
    assertTrue(AopUtils.isAopProxy(users));
    TenantContext.set(1L);
    var created = users.create("tester", " service-new ", "Strong123!", " viewer ");
    assertEquals("VIEWER", created.getRole());
    assertEquals(USER_SESSION.get(), BINDING_SESSION.get());
    String identity = checkIdentity("service-new");
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='USER_CREATE' AND target='service-new'", Integer.class));
    auth.authenticate("service-new", "Strong123!", null, encoder);
    users.setRole("tester", created.getId(), "operator");
    users.setEnabled("tester", created.getId(), false);
    users.changePassword("tester", created.getId(), "NewStrong123!", false);
    assertEquals(identity, checkIdentity("service-new"));
    assertEquals(3L, users.find(created.getId()).getPermissionVersion());
  }

  @Test @Order(3)
  void assignmentAndBusinessFailuresRollBackWithoutHalfCreate(CapturedOutput output) throws SQLException {
    TenantContext.set(1L);
    int usersBefore = count("users"), identitiesBefore = count("business_user_identity"), registryBefore = count("business_user_incarnation_registry");
    FAIL_BINDING.set(true);
    var assignment = assertThrows(IllegalStateException.class, () -> users.create("tester", "binding-failure", "Strong123!", "viewer"));
    assertEquals("User creation failed", assignment.getMessage());
    assertEquals(USER_SESSION.get(), BINDING_SESSION.get());
    FAIL_BINDING.set(false);
    doAnswer(invocation -> { invocation.callRealMethod(); throw new IllegalStateException("test business failure"); })
        .when(audit).recordUserCreate(eq("tester"), eq("audit-failure"), anyString());
    assertThrows(IllegalStateException.class, () -> users.create("tester", "audit-failure", "Strong123!", "viewer"));
    var auditFailure = assertThrows(IllegalStateException.class,
        () -> users.create("tester", "audit-db-failure", "Strong123!", "viewer"));
    assertEquals("User creation failed", auditFailure.getMessage());
    assertNull(auditFailure.getCause());
    assertFalse(output.toString().contains("audit-diagnostic-must-not-leak"));
    try (Connection observer = DriverManager.getConnection(URL, "create_d01_runtime", PASSWORD)) {
      assertEquals(usersBefore, scalar(observer, "SELECT COUNT(*) FROM users"));
      assertEquals(identitiesBefore, scalar(observer, "SELECT COUNT(*) FROM business_user_identity"));
      assertEquals(registryBefore, scalar(observer, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
      assertEquals(0, scalar(observer, "SELECT COUNT(*) FROM audit_logs WHERE target IN ('binding-failure','audit-failure','audit-db-failure')"));
    }
  }

  @Test @Order(4)
  void incompatibleOuterAndOtherConstraintsFailClosed() {
    TenantContext.set(1L);
    TransactionTemplate outer = new TransactionTemplate(manager);
    outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    assertThrows(UnexpectedRollbackException.class, () -> outer.executeWithoutResult(status -> {
      assertThrows(IllegalStateException.class, () -> users.create("test", "wrong-isolation", "Strong123!", "viewer"));
    }));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE username='wrong-isolation'", Integer.class));
    TenantContext.set(999999L);
    var fk = assertThrows(IllegalStateException.class, () -> users.create("test", "bad-tenant", "Strong123!", "viewer"));
    assertEquals("User creation failed", fk.getMessage());
    assertNull(fk.getCause());
  }

  @Test @Order(5)
  void duplicateAfterActualPrecheckUsesUniqueConstraint() throws Exception {
    TenantContext.set(1L);
    assertEquals("Username already exists", assertThrows(IllegalArgumentException.class,
        () -> users.create("test", "service-new", "Strong123!", "viewer")).getMessage());
    raceEntered = new CountDownLatch(1); raceRelease = new CountDownLatch(1);
    ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "create-race-worker"));
    try {
      Future<Throwable> result = worker.submit(() -> {
        TenantContext.set(1L);
        try { users.create("test", "race-name", "Strong123!", "viewer"); return null; }
        catch (Throwable failure) { return failure; }
        finally { TenantContext.clear(); }
      });
      assertTrue(raceEntered.await(8, TimeUnit.SECONDS));
      try (Connection c = DriverManager.getConnection(URL, "create_d01_runtime", PASSWORD); var s = c.createStatement()) {
        s.executeUpdate("INSERT INTO users(username,password,role,enabled,tenant_id) VALUES('race-name','fixture','OPERATOR',TRUE,1)");
      }
      raceRelease.countDown();
      Throwable conflict = result.get(8, TimeUnit.SECONDS);
      assertInstanceOf(IllegalArgumentException.class, conflict);
      assertEquals("Username already exists", conflict.getMessage());
      assertNull(conflict.getCause());
      assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE username='race-name'", Integer.class));
      assertEquals(0, identityCount("race-name"));
    } finally {
      raceRelease.countDown(); worker.shutdownNow(); assertTrue(worker.awaitTermination(8, TimeUnit.SECONDS));
    }
  }

  @Test @Order(6)
  void precheckPermissionFailureIsSanitized(CapturedOutput output) throws Exception {
    TenantContext.set(1L);
    try (Connection admin = DriverManager.getConnection(URL, "sa", ""); var s = admin.createStatement()) {
      s.execute("REVOKE SELECT ON users FROM create_d01_runtime");
    }
    try {
      var failure = assertThrows(IllegalStateException.class,
          () -> users.create("test", "read-permission-failure", "Strong123!", "viewer"));
      assertEquals("User creation failed", failure.getMessage());
      assertNull(failure.getCause());
      assertFalse(output.toString().contains("Not enough rights for object"));
    } finally {
      try (Connection admin = DriverManager.getConnection(URL, "sa", ""); var s = admin.createStatement()) {
        s.execute("GRANT SELECT ON users TO create_d01_runtime");
      }
    }
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE username='read-permission-failure'", Integer.class));
  }

  @Test @Order(7)
  void auditInstantDirectOrmControl() {
    CreateAuditInstantAssertions.direct(audit, logs, manager, em);
  }

  @Test @Order(8)
  void auditInstantFromRealUserService() {
    assertTrue(AopUtils.isAopProxy(users));
    CreateAuditInstantAssertions.service(users, logs, "instant-service");
    checkIdentity("instant-service");
    assertTrue(USER_SESSION.get() > 0);
    assertEquals(USER_SESSION.get(), BINDING_SESSION.get());
    assertEquals(USER_SESSION.get(), AUDIT_SESSION.get());
  }

  private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
  private static int scalar(Connection c, String sql) throws SQLException {
    try (var s = c.createStatement(); var rows = s.executeQuery(sql)) { rows.next(); return rows.getInt(1); }
  }
  private long id(String name) { return jdbc.queryForObject("SELECT id FROM users WHERE username=?", Long.class, name); }
  private int identityCount(String name) { return jdbc.queryForObject("SELECT COUNT(*) FROM business_user_identity b JOIN users u ON u.id=b.user_id WHERE u.username=?", Integer.class, name); }
  private String checkIdentity(String name) {
    var rows = jdbc.queryForList("SELECT b.incarnation FROM users u JOIN business_user_identity b ON b.user_id=u.id AND b.tenant_id=u.tenant_id JOIN business_user_incarnation_registry r ON r.incarnation=b.incarnation AND r.tenant_id=b.tenant_id WHERE u.username=?", String.class, name);
    assertEquals(1, rows.size());
    assertTrue(rows.get(0).matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"));
    return rows.get(0);
  }
  private static int session(Connection c) throws SQLException {
    try (var s = c.createStatement(); var r = s.executeQuery("SELECT SESSION_ID()")) { r.next(); return r.getInt(1); }
  }
  public static class UserWitness implements Trigger {
    public void fire(Connection c, Object[] oldRow, Object[] row) throws SQLException {
      USER_SESSION.set(session(c));
      if (c.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) throw new SQLException("wrong isolation");
    }
  }
  public static class BindingWitness implements Trigger {
    public void fire(Connection c, Object[] oldRow, Object[] row) throws SQLException {
      BINDING_SESSION.set(session(c));
      try (var s = c.prepareStatement("SELECT COUNT(*) FROM business_user_incarnation_registry WHERE incarnation=? AND tenant_id=?")) {
        s.setObject(1, row[2]); s.setObject(2, row[1]);
        try (var r = s.executeQuery()) { r.next(); if (r.getInt(1) != 1) throw new SQLException("registry missing"); }
      }
      if (FAIL_BINDING.get()) throw new SQLException("injected after registry", "45001");
    }
  }
  public static class RaceGate implements Trigger {
    public void fire(Connection c, Object[] oldRow, Object[] row) throws SQLException {
      if ("race-name".equals(row[1]) && Thread.currentThread().getName().equals("create-race-worker")) {
        raceEntered.countDown();
        try { if (!raceRelease.await(8, TimeUnit.SECONDS)) throw new SQLException("race timeout"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new SQLException("race interrupted"); }
      }
    }
  }
  public static class AuditFailure implements Trigger {
    public void fire(Connection c, Object[] oldRow, Object[] row) throws SQLException {
      if ("instant-service".equals(row[3])) AUDIT_SESSION.set(session(c));
      if ("audit-db-failure".equals(row[3])) throw new SQLException("audit-diagnostic-must-not-leak", "45001");
    }
  }
}
