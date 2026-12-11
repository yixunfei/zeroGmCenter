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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none",
    "app.scheduler.enabled=false", "app.scheduler.recovery.enabled=false", "app.data-platform.worker.enabled=false"})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@ExtendWith(OutputCaptureExtension.class)
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_IDENTITY_D03_PORT", matches = ".+")
class UserIdentityCreationMysqlTest {
  private static final String SUFFIX = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  private static final String DB = "gm_create_d01_" + SUFFIX;
  private static final String USER = "create_" + SUFFIX;
  private static final String PASSWORD = UUID.randomUUID() + "!" + UUID.randomUUID();
  private static String url;
  private static String installer;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    String port = System.getenv("GM_IDENTITY_D03_PORT");
    assertNotNull(port, "MySQL port is required");
    assertTrue(port.matches("[0-9]{1,5}"));
    Path secrets = Path.of(System.getenv("GM_IDENTITY_MYSQL_SECRETS"));
    installer = Files.readString(secrets.resolve("root-password.txt")).strip();
    String server = "jdbc:mysql://127.0.0.1:" + port + "/";
    url = server + DB;
    Files.writeString(secrets.resolve("create-d01-" + SUFFIX + "-runtime-password.txt"), PASSWORD,
        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    try (Connection admin = DriverManager.getConnection(server, "root", installer); var sql = admin.createStatement()) {
      sql.execute("CREATE DATABASE " + DB);
      try (var create = admin.prepareStatement("CREATE USER '" + USER + "'@'%' IDENTIFIED BY ?")) {
        create.setString(1, PASSWORD); create.execute();
      }
    }
    Flyway flyway = Flyway.configure().dataSource(url, "root", installer)
        .locations("classpath:db/migration", "classpath:db/vendor/mysql").load();
    flyway.migrate(); flyway.validate();
    try (Connection admin = admin(); var sql = admin.createStatement()) {
      String definer = "'gm_identity_def'@'%'", runtime = "'" + USER + "'@'%'";
      sql.execute("GRANT SELECT(id,tenant_id,business_incarnation),UPDATE(business_incarnation),TRIGGER ON " + DB + ".users TO " + definer);
      sql.execute("GRANT SELECT(incarnation,tenant_id),INSERT(incarnation,tenant_id) ON " + DB + ".business_user_incarnation_registry TO " + definer);
      sql.execute("GRANT EXECUTE ON PROCEDURE " + DB + ".gm_identity_v4_next TO " + definer);
      sql.execute("GRANT EXECUTE ON PROCEDURE " + DB + ".gm_identity_assign_first TO " + definer);
      sql.execute("GRANT SELECT,INSERT(id,username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version),UPDATE(username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version) ON " + DB + ".users TO " + runtime);
      sql.execute("GRANT SELECT ON " + DB + ".business_user_incarnation_registry TO " + runtime);
      sql.execute("GRANT EXECUTE ON PROCEDURE " + DB + ".gm_identity_assign_first TO " + runtime);
      sql.execute("GRANT SELECT,INSERT ON " + DB + ".audit_logs TO " + runtime);
      sql.execute("GRANT SELECT,UPDATE ON " + DB + ".refresh_tokens TO " + runtime);
      sql.execute("GRANT SELECT ON " + DB + ".tenants TO " + runtime);
      sql.execute("CREATE TABLE create_witness(user_id BIGINT, phase VARCHAR(12), connection_id BIGINT, isolation_level VARCHAR(32)) ENGINE=InnoDB");
      sql.execute("GRANT SELECT ON " + DB + ".create_witness TO " + runtime);
      sql.execute("CREATE TABLE create_gate(id INT PRIMARY KEY) ENGINE=InnoDB");
      sql.execute("INSERT INTO create_gate VALUES(1)");
      sql.execute("CREATE TABLE create_fail_control(enabled BOOLEAN NOT NULL) ENGINE=InnoDB");
      sql.execute("INSERT INTO create_fail_control VALUES(FALSE)");
      sql.execute("""
          CREATE TRIGGER create_audit_fail AFTER INSERT ON audit_logs FOR EACH ROW
          BEGIN
            IF NEW.target='mysql-instant-service' THEN
              INSERT INTO create_witness
                SELECT id,'audit',CONNECTION_ID(),@@transaction_isolation FROM users WHERE username=NEW.target;
            END IF;
            IF NEW.target='mysql-audit-db-failure' THEN
              SIGNAL SQLSTATE '45001' SET MESSAGE_TEXT='audit-diagnostic-must-not-leak';
            END IF;
          END
          """);
      sql.execute("""
          CREATE TRIGGER create_insert_witness AFTER INSERT ON users FOR EACH ROW
          INSERT INTO create_witness VALUES(NEW.id,'insert',CONNECTION_ID(),@@transaction_isolation)
          """);
      sql.execute("""
          CREATE TRIGGER create_assign_witness AFTER UPDATE ON users FOR EACH ROW
          BEGIN
            IF OLD.business_incarnation IS NULL AND NEW.business_incarnation IS NOT NULL THEN
              INSERT INTO create_witness VALUES(NEW.id,'assign',CONNECTION_ID(),@@transaction_isolation);
              IF NEW.username='mysql-assign-failure' OR
                  (NEW.username='operator' AND (SELECT enabled FROM create_fail_control LIMIT 1)) THEN
                IF EXISTS(SELECT 1 FROM business_user_incarnation_registry
                    WHERE incarnation=NEW.business_incarnation AND tenant_id=NEW.tenant_id) THEN
                  SIGNAL SQLSTATE '45001' SET MESSAGE_TEXT='test failure after registry';
                ELSE
                  SIGNAL SQLSTATE '45002' SET MESSAGE_TEXT='test registry missing';
                END IF;
              END IF;
            END IF;
          END
          """);
      sql.execute("""
          CREATE TRIGGER create_race_gate BEFORE INSERT ON users FOR EACH ROW
          BEGIN
            DECLARE v INT;
            IF NEW.username='mysql-race' AND NEW.password <> 'fixture' THEN
              SELECT id INTO v FROM create_gate WHERE id=1 FOR UPDATE;
            END IF;
          END
          """);
    }
    System.out.println("CREATE-D01 isolated schema=" + DB + ", runtime=" + USER);
    properties.add("spring.datasource.url", () -> url);
    properties.add("spring.datasource.username", () -> USER);
    properties.add("spring.datasource.password", () -> PASSWORD);
  }

  @Autowired UserService users;
  @Autowired StartupUserCreation startup;
  @Autowired AuthService auth;
  @Autowired PasswordEncoder encoder;
  @Autowired JdbcTemplate jdbc;
  @Autowired ApplicationContext context;
  @Autowired AuditLogRepository logs;
  @Autowired PlatformTransactionManager manager;
  @Autowired EntityManager em;
  @SpyBean AuditService audit;
  @MockBean TaskScheduler scheduler;

  @AfterEach void clear() { TenantContext.clear(); reset(audit); }

  @Test @Order(0) void startupFailureAndConfiguredTenant() throws Exception {
    assertEquals("User creation failed", assertThrows(IllegalStateException.class,
        () -> startup.bootstrap("mysql-assign-failure", "a-strong-password", 1)).getMessage());
    try (Connection c = admin(); var s = c.createStatement()) { s.executeUpdate("UPDATE create_fail_control SET enabled=TRUE"); }
    assertEquals("User creation failed", assertThrows(IllegalStateException.class,
        () -> startup.demo("demo-password")).getMessage());
    try (Connection c = admin(); var s = c.createStatement()) { s.executeUpdate("UPDATE create_fail_control SET enabled=FALSE"); }
    assertEquals(0, count("users"));
    assertEquals(0, count("business_user_incarnation_registry"));
    assertEquals(0, count("audit_logs"));
    try (Connection c = admin(); var s = c.createStatement()) {
      s.executeUpdate("INSERT INTO tenants(id,tenant_key,name) VALUES(2,'create-test-tenant','Create test tenant')");
    }
    startup.bootstrap("tenant-admin", "a-strong-password", 2);
    checkIdentity("tenant-admin"); checkConnection("tenant-admin");
    assertEquals(2L, jdbc.queryForObject("SELECT tenant_id FROM users WHERE username='tenant-admin'", Long.class));
    try (Connection c = admin(); var s = c.createStatement()) { s.executeUpdate("DELETE FROM users WHERE username='tenant-admin'"); }
  }

  @Test @Order(1) void startupPathsAndExistingLegacy() throws Exception {
    assertFalse(context.containsBean("bootstrapAdmin"));
    assertFalse(context.containsBean("seedDemoUser"));
    assertTrue(AopUtils.isAopProxy(startup));
    assertEquals(0, count("users"));
    new InitialAdminBootstrap().bootstrapAdmin(startup, "mysql-admin", "a-strong-password", 1).run();
    checkIdentity("mysql-admin"); checkConnection("mysql-admin");
    startup.bootstrap("ignored", "short", 1);
    try (Connection c = admin(); var s = c.createStatement()) {
      s.executeUpdate("INSERT INTO users(username,password,role,enabled,tenant_id) VALUES('operator','fixture','OPERATOR',TRUE,1)");
    }
    new DemoDataConfig().seedDemoUser(startup, "demo-password").run();
    assertNull(identity("operator"));
    try (Connection c = admin(); var s = c.createStatement()) { s.executeUpdate("DELETE FROM users WHERE username='operator'"); }
    new DemoDataConfig().seedDemoUser(startup, "demo-password").run();
    checkIdentity("operator"); checkConnection("operator");
    int usersBefore = count("users"); startup.demo("ignored"); assertEquals(usersBefore, count("users"));
  }

  @Test @Order(2) void serviceCommitAndOrdinaryUpdate() {
    assertTrue(AopUtils.isAopProxy(users));
    TenantContext.set(1L);
    var user = users.create("tester", "mysql-new", "Strong123!", " viewer ");
    assertEquals("VIEWER", user.getRole());
    String token = checkIdentity("mysql-new"); checkConnection("mysql-new");
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='USER_CREATE' AND target='mysql-new'", Integer.class));
    auth.authenticate("mysql-new", "Strong123!", null, encoder);
    users.setRole("tester", user.getId(), "operator");
    assertEquals(token, checkIdentity("mysql-new"));
  }

  @Test @Order(3) void databaseAndAuditFailureRollback(CapturedOutput output) throws SQLException {
    TenantContext.set(1L);
    int beforeUsers = count("users"), beforeRegistry = count("business_user_incarnation_registry");
    var fail = assertThrows(IllegalStateException.class,
        () -> users.create("tester", "mysql-assign-failure", "Strong123!", "viewer"));
    assertEquals("User creation failed", fail.getMessage()); assertNull(fail.getCause());
    doAnswer(invocation -> { invocation.callRealMethod(); throw new IllegalStateException("test business failure"); })
        .when(audit).recordUserCreate(eq("tester"), eq("mysql-audit-failure"), anyString());
    assertThrows(IllegalStateException.class,
        () -> users.create("tester", "mysql-audit-failure", "Strong123!", "viewer"));
    var auditFailure = assertThrows(IllegalStateException.class,
        () -> users.create("tester", "mysql-audit-db-failure", "Strong123!", "viewer"));
    assertEquals("User creation failed", auditFailure.getMessage()); assertNull(auditFailure.getCause());
    assertFalse(output.toString().contains("audit-diagnostic-must-not-leak"));
    try (Connection observer = DriverManager.getConnection(url, USER, PASSWORD)) {
      assertEquals(beforeUsers, scalar(observer, "SELECT COUNT(*) FROM users"));
      assertEquals(beforeRegistry, scalar(observer, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
      assertEquals(0, scalar(observer, "SELECT COUNT(*) FROM audit_logs WHERE target IN ('mysql-assign-failure','mysql-audit-failure','mysql-audit-db-failure')"));
    }
    TenantContext.set(999999L);
    var fk = assertThrows(IllegalStateException.class, () -> users.create("tester", "mysql-bad-tenant", "Strong123!", "viewer"));
    assertEquals("User creation failed", fk.getMessage()); assertNull(fk.getCause());
  }

  @Test @Order(4) void concurrentUsernameConflictIsNotGuessedFromPrecheck() throws Exception {
    TenantContext.set(1L);
    assertEquals("Username already exists", assertThrows(IllegalArgumentException.class,
        () -> users.create("tester", "mysql-new", "Strong123!", "viewer")).getMessage());
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try (Connection gate = admin(); Connection observer = admin()) {
      gate.setAutoCommit(false);
      try (var s = gate.createStatement(); var r = s.executeQuery("SELECT id FROM create_gate WHERE id=1 FOR UPDATE")) { assertTrue(r.next()); }
      Future<Throwable> result = worker.submit(() -> {
        TenantContext.set(1L);
        try { users.create("tester", "mysql-race", "Strong123!", "viewer"); return null; }
        catch (Throwable failure) { return failure; }
        finally { TenantContext.clear(); }
      });
      try {
        awaitBlocked(observer, result);
        try (Connection c = DriverManager.getConnection(url, USER, PASSWORD); var s = c.createStatement()) {
          s.executeUpdate("INSERT INTO users(username,password,role,enabled,tenant_id) VALUES('mysql-race','fixture','OPERATOR',TRUE,1)");
        }
      } finally { gate.commit(); }
      Throwable conflict = result.get(10, TimeUnit.SECONDS);
      assertInstanceOf(IllegalArgumentException.class, conflict);
      assertEquals("Username already exists", conflict.getMessage()); assertNull(conflict.getCause());
      assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE username='mysql-race'", Integer.class));
      assertNull(identity("mysql-race"));
    } finally { worker.shutdownNow(); assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS)); }
  }

  @Test @Order(5) void precheckPermissionFailureIsSanitized(CapturedOutput output) throws Exception {
    TenantContext.set(1L);
    try (Connection c = admin(); var s = c.createStatement()) {
      s.execute("REVOKE SELECT ON " + DB + ".users FROM '" + USER + "'@'%'");
    }
    try {
      var failure = assertThrows(IllegalStateException.class,
          () -> users.create("test", "mysql-read-failure", "Strong123!", "viewer"));
      assertEquals("User creation failed", failure.getMessage()); assertNull(failure.getCause());
      assertFalse(output.toString().contains("SELECT command denied"));
    } finally {
      try (Connection c = admin(); var s = c.createStatement()) {
        s.execute("GRANT SELECT ON " + DB + ".users TO '" + USER + "'@'%'");
      }
    }
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE username='mysql-read-failure'", Integer.class));
  }

  @Test @Order(6) void auditInstantDirectOrmControl() {
    CreateAuditInstantAssertions.direct(audit, logs, manager, em);
  }

  @Test @Order(7) void auditInstantFromRealUserService() {
    assertTrue(AopUtils.isAopProxy(users));
    CreateAuditInstantAssertions.service(users, logs, "mysql-instant-service");
    checkIdentity("mysql-instant-service");
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM users u "
        + "JOIN create_witness a ON a.user_id=u.id AND a.phase='insert' "
        + "JOIN create_witness b ON b.user_id=u.id AND b.phase='assign' AND b.connection_id=a.connection_id "
        + "JOIN create_witness c ON c.user_id=u.id AND c.phase='audit' AND c.connection_id=a.connection_id "
        + "WHERE u.username=? AND a.isolation_level='READ-COMMITTED' "
        + "AND b.isolation_level='READ-COMMITTED' AND c.isolation_level='READ-COMMITTED'",
        Integer.class, "mysql-instant-service"));
  }

  private static void awaitBlocked(Connection observer, Future<?> worker) throws SQLException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    try (var s = observer.prepareStatement("SELECT COUNT(*) FROM performance_schema.data_lock_waits w JOIN performance_schema.data_locks l ON w.REQUESTING_ENGINE_LOCK_ID=l.ENGINE_LOCK_ID WHERE l.OBJECT_SCHEMA=? AND l.OBJECT_NAME='create_gate'")) {
      s.setString(1, DB);
      do {
        try (var r = s.executeQuery()) { r.next(); if (r.getInt(1) > 0) return; }
        assertFalse(worker.isDone(), "create finished before lock wait was observed");
        Thread.yield();
      } while (System.nanoTime() < deadline);
    }
    fail("MySQL lock wait was not observed");
  }
  private static Connection admin() throws SQLException { return DriverManager.getConnection(url, "root", installer); }
  private static int scalar(Connection c, String sql) throws SQLException {
    try (var s = c.createStatement(); var rows = s.executeQuery(sql)) { rows.next(); return rows.getInt(1); }
  }
  private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
  private String identity(String name) { return jdbc.queryForObject("SELECT business_incarnation FROM users WHERE username=?", String.class, name); }
  private String checkIdentity(String name) {
    var rows = jdbc.queryForList("SELECT u.business_incarnation FROM users u JOIN business_user_incarnation_registry r ON r.incarnation=u.business_incarnation AND r.tenant_id=u.tenant_id WHERE u.username=?", String.class, name);
    assertEquals(1, rows.size());
    assertTrue(rows.get(0).matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"));
    return rows.get(0);
  }
  private void checkConnection(String name) {
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM users u JOIN create_witness a ON a.user_id=u.id AND a.phase='insert' JOIN create_witness b ON b.user_id=u.id AND b.phase='assign' AND a.connection_id=b.connection_id WHERE u.username=? AND a.isolation_level='READ-COMMITTED' AND b.isolation_level='READ-COMMITTED'", Integer.class, name));
  }
}
