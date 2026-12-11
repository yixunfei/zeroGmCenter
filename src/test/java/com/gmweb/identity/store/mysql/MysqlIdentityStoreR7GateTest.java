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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_IDENTITY_D03_PORT", matches = ".+")
class MysqlIdentityStoreR7GateTest {
  private static final String DB = "gm_identity_r7_d04_upgrade";
  private static final String DEFINER = "'gm_identity_def'@'%'";
  private static final String X = "2be0d1af-32ef-40dc-88a2-7214d9c9f912";
  private static final String Y = "2be0d1af-32ef-40dc-88a2-7214d9c9f913";
  private static final String Z = "2be0d1af-32ef-40dc-88a2-7214d9c9f914";
  private static final String W = "2be0d1af-32ef-40dc-88a2-7214d9c9f915";
  private static final String OLD = "INSERT INTO users(id,username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version) VALUES ";

  @Test
  void restrictedWritesWideInputHistoryAndCompetition() throws Exception {
    String port = System.getenv("GM_IDENTITY_D03_PORT");
    assertNotNull(port);
    assertTrue(port.matches("[0-9]{1,5}"));
    String url = "jdbc:mysql://127.0.0.1:" + port + "/" + DB;
    Path secrets = Path.of(System.getenv("GM_IDENTITY_MYSQL_SECRETS"));
    String installer = Files.readString(secrets.resolve("root-password.txt")).strip();
    String runtime = Files.readString(secrets.resolve("r7-d04-runtime-password.txt")).strip();
    try (Connection admin = DriverManager.getConnection(url, "root", installer);
         Connection a = DriverManager.getConnection(url, "r7_d04_runtime", runtime);
         Connection b = DriverManager.getConnection(url, "r7_d04_runtime", runtime)) {
      assertEquals("NONE", value(a, "SELECT CURRENT_ROLE()"));
      execute(b, "SET SESSION innodb_lock_wait_timeout=6");
      assertEquals("1", value(a, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
      execute(admin, "INSERT INTO tenants(id,tenant_key,name) VALUES(908,'d04-other','D04 other')");
      directWrites(a);
      String generator = Files.readString(Path.of("src/main/resources/db/vendor/mysql/V57__business_user_identity.sql"))
          .split("DELIMITER \\$\\$", 2)[1].split("\\$\\$", 2)[0].strip();
      execute(admin, "DROP PROCEDURE gm_identity_v4_next");
      try {
        createGenerator(admin, "CREATE DEFINER=" + DEFINER
            + " PROCEDURE gm_identity_v4_next(OUT p_raw LONGTEXT CHARACTER SET utf8mb4)"
            + " SQL SECURITY DEFINER SET p_raw=@d04_test_generator");
        a.setAutoCommit(false);
        b.setAutoCommit(false);
        verifyInputsAndHistory(admin, a);
        compete(admin, a, b, 906, 907, Z, "23000");
        compete(admin, a, b, 909, 909, W, "ALREADY_ASSIGNED");
        assertEquals("5", value(admin, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
        assertEquals("4", value(admin, "SELECT COUNT(*) FROM users WHERE business_incarnation IS NOT NULL"));
      } finally {
        execute(admin, "DROP PROCEDURE IF EXISTS gm_identity_v4_next");
        createGenerator(admin, generator);
      }
      System.out.println("MySQL V57: test generator restored with the reviewed procedure grant");
    }
  }

  private static void directWrites(Connection runtime) throws SQLException {
    execute(runtime, OLD + row(903, "d04-legacy", 1) + "," + row(904, "d04-input", 1) + "," + row(905, "d04-other-user", 908)
        + "," + row(907, "d04-token-b", 1) + "," + row(909, "d04-row-lock", 1));
    execute(runtime, OLD.replace("INSERT", "INSERT IGNORE") + row(903, "d04-conflict", 1) + "," + row(906, "d04-token-a", 1));
    execute(runtime, "UPDATE users SET failed_login_attempts=1,password='fixture-update' WHERE id=903");
    assertEquals("2", value(runtime, "SELECT COUNT(*) FROM users WHERE id IN (903,906) AND business_incarnation IS NULL"));
    String directInsert = OLD.replace("permission_version)", "permission_version,business_incarnation)");
    String attempted = row(903, "d04-direct", 1).replace(")", ",'" + X + "')");
    for (String sql : List.of(
        directInsert + attempted,
        directInsert + attempted.replace("'" + X + "'", "NULL"),
        directInsert.replace("INSERT", "INSERT IGNORE") + attempted + "," + attempted,
        directInsert + attempted + " ON DUPLICATE KEY UPDATE business_incarnation=VALUES(business_incarnation)",
        directInsert.replace("INSERT", "REPLACE") + attempted,
        "UPDATE users SET business_incarnation=NULL WHERE id=901",
        "UPDATE IGNORE users SET business_incarnation='" + X + "' WHERE id IN (901,904)",
        "UPDATE users SET id=1001 WHERE id=904",
        "DELETE FROM business_user_incarnation_registry",
        "UPDATE business_user_incarnation_registry SET tenant_id=908",
        "DROP TRIGGER gm_identity_users_update",
        "CALL gm_identity_v4_next(@d04_output)")) {
      SQLException rejected = assertThrows(SQLException.class, () -> execute(runtime, sql));
      int code = rejected.getErrorCode();
      assertTrue(code == 1142 || code == 1143 || code == 1370, "expected privilege denial, code=" + code);
    }
    denied(runtime, "45000", "UPDATE users SET tenant_id=908 WHERE id=904");
    denied(runtime, "23000", OLD + row(910, "d04-legacy", 1));
    denied(runtime, "23000", OLD + row(910, "d04-bad-tenant", 90999));
    assertEquals("1", value(runtime, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
    System.out.println("MySQL V57: direct writes denied; old multirow IGNORE and ordinary login-column update preserved");
  }

  private static void verifyInputsAndHistory(Connection admin, Connection runtime) throws SQLException {
    for (String raw : List.of("", " ", X + " ", X.toUpperCase(Locale.ROOT), X.substring(0, 14) + "5" + X.substring(15),
        X.substring(0, 19) + "7" + X.substring(20), "é" + X.substring(1), X.repeat(100), "malformed")) {
      setGenerator(runtime, raw);
      denied(runtime, "45000", "CALL gm_identity_assign_first(1,904,@d04_result)");
    }
    runtime.commit();
    assertEquals("1", value(admin, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
    assertEquals("1", value(admin, "SELECT COUNT(*) FROM users WHERE id=904 AND business_incarnation IS NULL"));
    setGenerator(runtime, X);
    assertEquals("ASSIGNED", call(runtime, 904));
    runtime.commit();
    execute(admin, "DELETE FROM users WHERE id=904");
    assertEquals("2", value(admin, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
    execute(admin, OLD + row(904, "d04-rebuilt", 1));
    denied(runtime, "23000", "CALL gm_identity_assign_first(1,904,@d04_result)");
    denied(runtime, "23000", "CALL gm_identity_assign_first(908,905,@d04_result)");
    runtime.commit();
    setGenerator(runtime, Y);
    assertEquals("ASSIGNED", call(runtime, 904));
    runtime.commit();
    System.out.println("MySQL V57: 9 illegal original values denied; fixed v4, deletion history, same/cross-tenant reuse and new v4 verified");
  }

  private static void compete(Connection admin, Connection a, Connection b, long first, long second,
      String token, String outcome) throws Exception {
    setGenerator(a, token);
    setGenerator(b, token);
    long waiter = Long.parseLong(value(b, "SELECT CONNECTION_ID()"));
    b.commit();
    assertEquals("ASSIGNED", call(a, first));
    var executor = Executors.newSingleThreadExecutor();
    var ready = new CountDownLatch(1);
    try {
      var waiting = executor.submit(() -> {
        ready.countDown();
        String result;
        try {
          result = call(b, second);
        } catch (SQLException exception) {
          result = exception.getSQLState();
        }
        b.commit();
        return result;
      });
      assertTrue(ready.await(3, TimeUnit.SECONDS));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      boolean blocked = false;
      do {
        blocked = "1".equals(value(admin, "SELECT EXISTS (SELECT 1 FROM performance_schema.data_lock_waits w "
            + "JOIN performance_schema.threads t ON t.THREAD_ID=w.REQUESTING_THREAD_ID WHERE t.PROCESSLIST_ID=" + waiter + ")"));
      } while (!blocked && !waiting.isDone() && System.nanoTime() < deadline);
      assertTrue(blocked, "second independent connection must wait on a database lock");
      a.commit();
      assertEquals(outcome, waiting.get(5, TimeUnit.SECONDS));
      System.out.println("MySQL V57: observed lock wait; committed winner and waiter outcome=" + outcome);
    } catch (ExecutionException exception) {
      fail("waiter failed without a classified outcome");
    } finally {
      a.rollback();
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(8, TimeUnit.SECONDS), "waiter did not terminate");
    }
  }

  private static void setGenerator(Connection connection, String value) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("SET @d04_test_generator=?")) {
      statement.setString(1, value);
      statement.execute();
    }
  }

  private static void createGenerator(Connection admin, String definition) throws SQLException {
    execute(admin, definition);
    execute(admin, "GRANT EXECUTE ON PROCEDURE " + DB + ".gm_identity_v4_next TO " + DEFINER);
  }

  private static String call(Connection connection, long user) throws SQLException {
    execute(connection, "CALL gm_identity_assign_first(1," + user + ",@d04_result)");
    return value(connection, "SELECT @d04_result");
  }

  private static String row(long id, String name, long tenant) {
    return "(" + id + ",'" + name + "','fixture','OPERATOR',TRUE," + tenant + ",CURRENT_TIMESTAMP,0,NULL,0)";
  }

  private static void denied(Connection connection, String state, String sql) {
    SQLException failure = assertThrows(SQLException.class, () -> execute(connection, sql));
    assertEquals(state, failure.getSQLState());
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
