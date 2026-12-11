package com.gmweb.identity.store.mysql;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

/** One-time continuation against the preserved D03 fixtures and reviewed objects. */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_IDENTITY_D03_PORT", matches = ".+")
class MysqlIdentityStoreD04ContinuationTest {
  @Test
  void restrictedCallCurrentReadAndFailureCommit() throws Exception {
    String port = System.getenv("GM_IDENTITY_D03_PORT");
    assertNotNull(port);
    assertTrue(port.matches("[0-9]{1,5}"));
    String url = "jdbc:mysql://127.0.0.1:" + port + "/gm_identity_r6_d03";
    Path secrets = Path.of(System.getenv("GM_IDENTITY_MYSQL_SECRETS"));
    String installer = Files.readString(secrets.resolve("root-password.txt")).strip();
    String runtime = Files.readString(secrets.resolve("runtime-password.txt")).strip();
    String phase = "connect";
    try (Connection admin = DriverManager.getConnection(url, "root", installer);
         Connection writer = DriverManager.getConnection(url, "r6_runtime", runtime);
         Connection reader = DriverManager.getConnection(url, "r6_runtime", runtime)) {
      assertEquals("Y", value(admin, "SELECT account_locked FROM mysql.user WHERE user='gm_identity_def' AND host='%'"));
      assertEquals("NONE", value(writer, "SELECT CURRENT_ROLE()"));
      assertEquals("1", value(writer, "SELECT failed_login_attempts FROM users WHERE id=1"));
      assertCounts(writer, "0");
      phase = "approved procedure grant";
      execute(admin, "GRANT EXECUTE ON PROCEDURE gm_identity_r6_d03.gm_identity_assign_first TO 'gm_identity_def'@'%'");
      System.out.println("Applied V06 procedure-level grant");
      writer.setAutoCommit(false);
      reader.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
      reader.setAutoCommit(false);
      assertCounts(reader, "0");
      phase = "restricted first CALL";
      assertEquals("ASSIGNED", call(writer, 1, 1));
      writer.commit();
      System.out.println("Restricted CALL and assignment commit succeeded");
      phase = "current read from existing snapshot";
      assertCounts(reader, "0");
      assertEquals("ALREADY_ASSIGNED", call(reader, 1, 1));
      assertEquals("NOT_FOUND_OR_TENANT_MISMATCH", call(reader, 2, 1));
      reader.commit();
      System.out.println("Current read and tenant mismatch succeeded");

      phase = "post-registration database failure";
      SQLException failure = assertThrows(SQLException.class, () -> call(writer, 1, 2));
      System.out.println("Failure SQLSTATE=" + failure.getSQLState() + ", code=" + failure.getErrorCode());
      assertEquals("45001", failure.getSQLState());
      phase = "commit without rollback and fresh connection";
      try {
        writer.commit();
        System.out.println("Commit after failed statement succeeded");
      } catch (SQLException exception) {
        System.out.println("Commit rejected SQLSTATE=" + exception.getSQLState() + ", code=" + exception.getErrorCode());
      }
      try (Connection observer = DriverManager.getConnection(url, "r6_runtime", runtime)) {
        assertCounts(observer, "1");
        assertEquals("0", value(observer, "SELECT COUNT(*) FROM users WHERE id=2 AND business_incarnation IS NOT NULL"));
      }
      System.out.println("Fresh connection: users=2, assigned=1, registry=1, failed user unassigned");
    } catch (SQLException exception) {
      throw new SQLException(phase + " failed (sanitized)", exception.getSQLState(), exception.getErrorCode());
    }
  }

  private static void assertCounts(Connection connection, String assigned) throws SQLException {
    assertEquals("2", value(connection, "SELECT COUNT(*) FROM users"));
    assertEquals(assigned, value(connection, "SELECT COUNT(*) FROM users WHERE business_incarnation IS NOT NULL"));
    assertEquals(assigned, value(connection, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
  }

  private static String call(Connection connection, long tenant, long user) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("CALL gm_identity_assign_first(?, ?, @gate_result)")) {
      statement.setLong(1, tenant);
      statement.setLong(2, user);
      statement.execute();
    }
    return value(connection, "SELECT @gate_result");
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static String value(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
      assertTrue(rows.next());
      return rows.getString(1);
    }
  }
}
