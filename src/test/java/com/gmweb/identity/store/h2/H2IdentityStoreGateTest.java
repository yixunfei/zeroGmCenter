package com.gmweb.identity.store.h2;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.api.Trigger;
import org.junit.jupiter.api.Test;

/** Ordered feasibility gate: a failed assertion stops the remaining checks on this path. */
class H2IdentityStoreGateTest {
  private static final String X = "2be0d1af-32ef-40dc-88a2-7214d9c9f912";
  private static final String PATTERN = "^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$";
  private static final AtomicInteger AFTER_REGISTRATION = new AtomicInteger();

  @Test void restrictedRoleStatementScopeAndFailureCommitGate() throws Exception {
    String url = "jdbc:h2:mem:r6_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=MySQL";
    String password = UUID.randomUUID().toString().replace("-", "");
    try (Connection admin = DriverManager.getConnection(url, "sa", "")) {
      install(admin, password);
      assertEquals(0, scalar(admin, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.USERS WHERE USER_NAME='R6_RUNTIME' AND IS_ADMIN=TRUE"));
      assertEquals(0, scalar(admin, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.RIGHTS WHERE GRANTEE='PUBLIC' AND TABLE_NAME IN ('USERS','BUSINESS_USER_IDENTITY','BUSINESS_USER_INCARNATION_REGISTRY')"));
      try (Connection runtime = DriverManager.getConnection(url, "r6_runtime", password)) {
        runtime.setAutoCommit(false);
        sql(runtime, "INSERT INTO users(id,tenant_id,username) VALUES(1,1,'first'),(2,1,'second')");
        sql(runtime, "UPDATE users SET username='first_updated' WHERE id=1");
        runtime.commit();
        H2IdentityStore store = new H2IdentityStore();
        assertEquals(H2IdentityStore.Result.ASSIGNED, store.assignFirst(runtime, 1, 1));
        runtime.commit();
        assertEquals(H2IdentityStore.Result.ALREADY_ASSIGNED, store.assignFirst(runtime, 1, 1));
        assertEquals(H2IdentityStore.Result.NOT_FOUND_OR_TENANT_MISMATCH, store.assignFirst(runtime, 2, 1));
        runtime.commit();
        System.out.println("gate: restricted role, embedded scope and successful assignment passed");

        denied(runtime, "binding zero-source INSERT", "INSERT INTO business_user_identity(user_id,tenant_id,incarnation) SELECT 99,1,'" + X + "' WHERE FALSE");
        denied(runtime, "registry zero-source INSERT", "INSERT INTO business_user_incarnation_registry(incarnation,tenant_id) SELECT '" + X + "',1 WHERE FALSE");
        denied(runtime, "direct binding INSERT", "INSERT INTO business_user_identity(user_id,tenant_id,incarnation) VALUES(2,1,'" + X + "')");
        denied(runtime, "binding INSERT IGNORE", "INSERT IGNORE INTO business_user_identity(user_id,tenant_id,incarnation) VALUES(2,1,'" + X + "')");
        denied(runtime, "binding multivalue INSERT", "INSERT INTO business_user_identity(user_id,tenant_id,incarnation) VALUES(2,1,'" + X + "'),(3,1,'" + X + "')");
        denied(runtime, "binding CAST INSERT", "INSERT INTO business_user_identity(user_id,tenant_id,incarnation) VALUES(2,1,CAST('" + X + " ' AS VARCHAR(36)))");
        denied(runtime, "binding self UPDATE", "UPDATE business_user_identity SET incarnation=incarnation WHERE user_id=1");
        denied(runtime, "registry DELETE", "DELETE FROM business_user_incarnation_registry");
        denied(runtime, "user tenant change", "UPDATE users SET tenant_id=2 WHERE id=2");
        denied(runtime, "user id change", "UPDATE users SET id=9 WHERE id=2");
        denied(runtime, "H2 MERGE KEY", "MERGE INTO business_user_identity KEY(user_id) VALUES(2,1,'" + X + "')");
        denied(runtime, "H2 MERGE USING insert", "MERGE INTO business_user_identity b USING (SELECT 2 AS uid, 1 AS tid, '" + X + "' AS val) s ON b.user_id=s.uid WHEN NOT MATCHED THEN INSERT(user_id,tenant_id,incarnation) VALUES(s.uid,s.tid,s.val)");
        denied(runtime, "H2 MERGE USING zero-source", "MERGE INTO business_user_identity b USING (SELECT 2 AS uid, 1 AS tid, '" + X + "' AS val WHERE FALSE) s ON b.user_id=s.uid WHEN NOT MATCHED THEN INSERT(user_id,tenant_id,incarnation) VALUES(s.uid,s.tid,s.val)");
        runtime.commit();
        System.out.println("gate: restricted SQL paths rejected");

        AFTER_REGISTRATION.set(0);
        assertThrows(SQLException.class, () -> store.assignFirst(runtime, 1, 2));
        assertEquals(1, AFTER_REGISTRATION.get(), "test failure must occur after registry INSERT");
        String commitResult;
        try { runtime.commit(); commitResult = "success"; }
        catch (SQLException exception) { commitResult = "rejected:" + exception.getSQLState(); }
        try (Connection observer = DriverManager.getConnection(url, "r6_runtime", password)) {
          assertEquals(2, scalar(observer, "SELECT COUNT(*) FROM users"));
          assertEquals(1, scalar(observer, "SELECT COUNT(*) FROM business_user_identity"));
          assertEquals(1, scalar(observer, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
          assertEquals(0, scalar(observer, "SELECT COUNT(*) FROM business_user_identity WHERE user_id=2"));
        }
        System.out.println("gate: failure after registry, commit=" + commitResult + ", no new binding or registry");
      }
    }
  }

  private static void install(Connection admin, String password) throws SQLException {
    sql(admin, "CREATE TABLE users(id BIGINT PRIMARY KEY,tenant_id BIGINT NOT NULL,username VARCHAR(100) NOT NULL UNIQUE, UNIQUE(id,tenant_id))");
    sql(admin, "CREATE TABLE business_user_incarnation_registry(incarnation VARCHAR(36) NOT NULL PRIMARY KEY,tenant_id BIGINT NOT NULL,UNIQUE(incarnation,tenant_id), CHECK (CHAR_LENGTH(incarnation)=36 AND REGEXP_LIKE(incarnation,'" + PATTERN + "')))");
    sql(admin, "CREATE TABLE business_user_identity(user_id BIGINT PRIMARY KEY,tenant_id BIGINT NOT NULL,incarnation VARCHAR(36) NOT NULL UNIQUE, CHECK (CHAR_LENGTH(incarnation)=36 AND REGEXP_LIKE(incarnation,'" + PATTERN + "')), FOREIGN KEY(user_id,tenant_id) REFERENCES users(id,tenant_id) ON DELETE CASCADE, FOREIGN KEY(incarnation,tenant_id) REFERENCES business_user_incarnation_registry(incarnation,tenant_id))");
    trigger(admin, "binding_stmt", "BEFORE INSERT", "business_user_identity", false, H2InsertStatementGuard.class);
    trigger(admin, "binding_row", "BEFORE INSERT", "business_user_identity", true, H2BindingRowGuard.class);
    trigger(admin, "registry_stmt", "BEFORE INSERT", "business_user_incarnation_registry", false, H2InsertStatementGuard.class);
    trigger(admin, "registry_row", "BEFORE INSERT", "business_user_incarnation_registry", true, H2RegistryRowGuard.class);
    trigger(admin, "users_row", "BEFORE UPDATE", "users", true, H2UserUpdateGuard.class);
    trigger(admin, "test_failure", "AFTER INSERT", "business_user_identity", true, FailAfterBinding.class);
    try { sql(admin, "CREATE USER r6_runtime PASSWORD '" + password + "'"); }
    catch (SQLException exception) { throw new SQLException("isolated runtime role creation failed", exception.getSQLState()); }
    sql(admin, "GRANT SELECT,INSERT,UPDATE ON users TO r6_runtime");
    sql(admin, "GRANT SELECT,INSERT ON business_user_identity TO r6_runtime");
    sql(admin, "GRANT SELECT,INSERT ON business_user_incarnation_registry TO r6_runtime");
  }

  private static void trigger(Connection c, String name, String event, String table, boolean row, Class<?> type)
      throws SQLException {
    sql(c, "CREATE TRIGGER " + name + " " + event + " ON " + table + (row ? " FOR EACH ROW" : "") + " CALL '" + type.getName() + "'");
  }

  private static void denied(Connection c, String label, String statement) throws SQLException {
    try {
      sql(c, statement);
      fail(label + " was accepted");
    } catch (SQLException exception) {
      String state = exception.getSQLState();
      // Unsupported grammar is not a permission or guard denial.
      assertFalse("42000".equals(state) || "42001".equals(state) || "42102".equals(state),
          label + " unsupported syntax: " + state);
      System.out.println("gate: " + label + " rejected SQLSTATE=" + state);
    }
  }

  private static void sql(Connection c, String statement) throws SQLException {
    try (Statement s = c.createStatement()) { s.execute(statement); }
  }

  private static int scalar(Connection c, String statement) throws SQLException {
    try (Statement s = c.createStatement(); ResultSet rows = s.executeQuery(statement)) {
      assertTrue(rows.next());
      return rows.getInt(1);
    }
  }

  public static final class FailAfterBinding implements Trigger {
    @Override public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
      if (((Number) newRow[0]).longValue() != 2) return;
      try (PreparedStatement statement = connection.prepareStatement(
          "SELECT COUNT(*) FROM business_user_incarnation_registry WHERE incarnation=? AND tenant_id=?")) {
        statement.setString(1, (String) newRow[2]);
        statement.setLong(2, ((Number) newRow[1]).longValue());
        try (ResultSet rows = statement.executeQuery()) {
          if (rows.next() && rows.getInt(1) == 1) AFTER_REGISTRATION.incrementAndGet();
        }
      }
      throw new SQLException("test-only failure after registration", "45001");
    }
  }
}
