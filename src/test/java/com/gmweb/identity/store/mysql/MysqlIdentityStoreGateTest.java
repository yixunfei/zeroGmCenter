package com.gmweb.identity.store.mysql;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

/** Uses a dedicated disposable test database and dedicated accounts, never an existing schema. */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_IDENTITY_MYSQL_URL", matches = ".+")
class MysqlIdentityStoreGateTest {
  private static final String DB = "gm_identity_r6_d03";
  private static final String X = "2be0d1af-32ef-40dc-88a2-7214d9c9f912";
  private static final String REGEX = "^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$";

  @Test void restrictedDefinerAndFailureCommitGate() throws Exception {
    String url = required("GM_IDENTITY_MYSQL_URL");
    Path secrets = Path.of(required("GM_IDENTITY_MYSQL_SECRETS"));
    String rootPassword = Files.readString(secrets.resolve("root-password.txt")).strip();
    String runtimePassword = Files.readString(secrets.resolve("runtime-password.txt")).strip();
    try (Connection admin = DriverManager.getConnection(url, "root", rootPassword)) {
      System.out.println("gate: MySQL authenticated, version=" + string(admin, "SELECT VERSION()"));
      install(admin, runtimePassword);
      assertEquals("Y", string(admin, "SELECT account_locked FROM mysql.user WHERE user='gm_identity_def' AND host='%'"));
      assertEquals(0, scalar(admin, "SELECT COUNT(*) FROM mysql.default_roles WHERE USER IN ('gm_identity_def','r6_runtime')"));
      try (Connection runtime = DriverManager.getConnection(url, "r6_runtime", runtimePassword)) {
        assertEquals("NONE", string(runtime, "SELECT CURRENT_ROLE()"));
        runtime.setAutoCommit(false);
        sql(runtime, "INSERT INTO users(id,username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version) VALUES (1,'one','x','OPERATOR',TRUE,1,CURRENT_TIMESTAMP,0,NULL,0),(2,'two','x','OPERATOR',TRUE,1,CURRENT_TIMESTAMP,0,NULL,0)");
        sql(runtime, "UPDATE users SET failed_login_attempts=1 WHERE id=1");
        runtime.commit();
        System.out.println("gate: old-column INSERT and ordinary UPDATE passed");
        denied(runtime, "identity explicit NULL", "INSERT INTO users(id,username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version,business_incarnation) VALUES(3,'three','x','OPERATOR',TRUE,1,CURRENT_TIMESTAMP,0,NULL,0,NULL)");
        denied(runtime, "identity direct update", "UPDATE users SET business_incarnation='" + X + "' WHERE id=1");
        denied(runtime, "identity update IGNORE", "UPDATE IGNORE users SET business_incarnation='" + X + "' WHERE id=1");
        denied(runtime, "identity insert upsert", "INSERT INTO users(id,username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version,business_incarnation) VALUES(1,'one','x','OPERATOR',TRUE,1,CURRENT_TIMESTAMP,0,NULL,0,'" + X + "') ON DUPLICATE KEY UPDATE business_incarnation=VALUES(business_incarnation)");
        denied(runtime, "identity REPLACE", "REPLACE INTO users(id,username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version,business_incarnation) VALUES(1,'one','x','OPERATOR',TRUE,1,CURRENT_TIMESTAMP,0,NULL,0,'" + X + "')");
        denied(runtime, "registry direct insert", "INSERT INTO business_user_incarnation_registry(incarnation,tenant_id) VALUES('" + X + "',1)");
        denied(runtime, "generator direct call", "CALL gm_identity_v4_next(@not_allowed)");
        runtime.commit();

        try {
          assertEquals("ASSIGNED", call(runtime, 1, 1));
        } catch (SQLException exception) {
          System.out.println("gate: first assignment failed SQLSTATE=" + exception.getSQLState() + " code=" + exception.getErrorCode());
          if (exception.getErrorCode() == 1370) System.out.println("gate: " + exception.getMessage());
          throw new SQLException("first assignment failed; see sanitized gate result", exception.getSQLState(), exception.getErrorCode());
        }
        runtime.commit();
        assertEquals("ALREADY_ASSIGNED", call(runtime, 1, 1));
        assertEquals("NOT_FOUND_OR_TENANT_MISMATCH", call(runtime, 2, 1));
        runtime.commit();
        System.out.println("gate: locked minimal definer assignment and current read passed");

        SQLException failure = assertThrows(SQLException.class, () -> call(runtime, 1, 2));
        assertEquals("45001", failure.getSQLState(), "failure must be injected after registry INSERT");
        String commitResult;
        try { runtime.commit(); commitResult = "success"; }
        catch (SQLException exception) { commitResult = "rejected:" + exception.getSQLState(); }
        try (Connection observer = DriverManager.getConnection(url, "r6_runtime", runtimePassword)) {
          assertEquals(2, scalar(observer, "SELECT COUNT(*) FROM users"));
          assertEquals(1, scalar(observer, "SELECT COUNT(*) FROM users WHERE business_incarnation IS NOT NULL"));
          assertEquals(1, scalar(observer, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
        }
        System.out.println("gate: failure after registry, commit=" + commitResult + ", no new identity or registry");
      }
    }
  }

  private static void install(Connection admin, String password) throws Exception {
    sql(admin, "CREATE TABLE business_user_incarnation_registry(incarnation VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,tenant_id BIGINT NOT NULL,UNIQUE KEY uq_registry_tenant(incarnation,tenant_id),CHECK (CHAR_LENGTH(incarnation)=36 AND OCTET_LENGTH(incarnation)=36 AND REGEXP_LIKE(incarnation,'" + REGEX + "','c'))) ENGINE=InnoDB");
    sql(admin, "CREATE TABLE users(id BIGINT NOT NULL PRIMARY KEY,username VARCHAR(100) NOT NULL UNIQUE,password VARCHAR(255) NOT NULL,role VARCHAR(30) NOT NULL,enabled BOOLEAN NOT NULL,tenant_id BIGINT NOT NULL,updated_at DATETIME NOT NULL,failed_login_attempts INT NOT NULL,locked_until DATETIME NULL,permission_version BIGINT NOT NULL,business_incarnation VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,UNIQUE KEY uq_users_id_tenant(id,tenant_id),UNIQUE KEY uq_users_incarnation(business_incarnation),CONSTRAINT fk_identity_registry FOREIGN KEY(business_incarnation,tenant_id) REFERENCES business_user_incarnation_registry(incarnation,tenant_id),CHECK(business_incarnation IS NULL OR (CHAR_LENGTH(business_incarnation)=36 AND OCTET_LENGTH(business_incarnation)=36 AND REGEXP_LIKE(business_incarnation,'" + REGEX + "','c')))) ENGINE=InnoDB");
    sql(admin, "CREATE USER 'gm_identity_def'@'%' ACCOUNT LOCK");
    try (PreparedStatement create = admin.prepareStatement("CREATE USER 'r6_runtime'@'%' IDENTIFIED BY ?")) {
      create.setString(1, password);
      create.execute();
    } catch (SQLException exception) {
      throw new SQLException("isolated runtime role creation failed", exception.getSQLState(), exception.getErrorCode());
    }
    sql(admin, "GRANT SELECT(id,tenant_id,business_incarnation),UPDATE(business_incarnation),TRIGGER ON " + DB + ".users TO 'gm_identity_def'@'%'");
    sql(admin, "GRANT SELECT(incarnation,tenant_id),INSERT(incarnation,tenant_id) ON " + DB + ".business_user_incarnation_registry TO 'gm_identity_def'@'%'");
    installResource(admin, "10-gm-identity-v4-next.sql");
    installResource(admin, "11-gm-identity-assign-first.sql");
    installResource(admin, "12-users-insert-guard.sql");
    installResource(admin, "13-users-update-guard.sql");
    sql(admin, "GRANT EXECUTE ON PROCEDURE " + DB + ".gm_identity_v4_next TO 'gm_identity_def'@'%'");
    sql(admin, "GRANT SELECT,INSERT(id,username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version),UPDATE(username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version) ON " + DB + ".users TO 'r6_runtime'@'%'");
    sql(admin, "GRANT SELECT ON " + DB + ".business_user_incarnation_registry TO 'r6_runtime'@'%'");
    sql(admin, "GRANT EXECUTE ON PROCEDURE " + DB + ".gm_identity_assign_first TO 'r6_runtime'@'%'");
    sql(admin, "CREATE TRIGGER gate_failure AFTER UPDATE ON users FOR EACH ROW BEGIN DECLARE v_seen INT DEFAULT 0; IF NEW.id=2 AND OLD.business_incarnation IS NULL AND NEW.business_incarnation IS NOT NULL THEN SELECT COUNT(*) INTO v_seen FROM business_user_incarnation_registry WHERE incarnation=NEW.business_incarnation AND tenant_id=NEW.tenant_id; IF v_seen=1 THEN SIGNAL SQLSTATE '45001' SET MESSAGE_TEXT='test failure after registry'; ELSE SIGNAL SQLSTATE '45002' SET MESSAGE_TEXT='test expected registry missing'; END IF; END IF; END");
  }

  private static void installResource(Connection admin, String name) throws Exception {
    try (InputStream input = MysqlIdentityStoreGateTest.class.getResourceAsStream("/identity/mysql/" + name)) {
      assertNotNull(input, "missing production SQL resource");
      sql(admin, new String(input.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static String call(Connection connection, long tenant, long user) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("CALL gm_identity_assign_first(?, ?, @gate_result)")) {
      statement.setLong(1, tenant);
      statement.setLong(2, user);
      statement.execute();
    }
    return string(connection, "SELECT @gate_result");
  }

  private static void denied(Connection connection, String label, String statement) throws SQLException {
    try {
      sql(connection, statement);
      fail(label + " was accepted");
    } catch (SQLException exception) {
      assertTrue(exception.getErrorCode() == 1142 || exception.getErrorCode() == 1143
          || exception.getErrorCode() == 1370, label + " was not a privilege rejection: " + exception.getErrorCode());
      System.out.println("gate: " + label + " rejected code=" + exception.getErrorCode());
    }
  }

  private static String required(String name) {
    String value = System.getenv(name);
    assertNotNull(value, name + " is required; missing environment is not a skipped pass");
    return value;
  }

  private static void sql(Connection connection, String statement) throws SQLException {
    try (Statement query = connection.createStatement()) { query.execute(statement); }
  }

  private static String string(Connection connection, String statement) throws SQLException {
    try (Statement query = connection.createStatement(); ResultSet rows = query.executeQuery(statement)) {
      assertTrue(rows.next());
      return rows.getString(1);
    }
  }

  private static int scalar(Connection connection, String statement) throws SQLException {
    try (Statement query = connection.createStatement(); ResultSet rows = query.executeQuery(statement)) {
      assertTrue(rows.next());
      return rows.getInt(1);
    }
  }
}
