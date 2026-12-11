package com.gmweb.identity.store.mysql;

import static org.junit.jupiter.api.Assertions.*;

import com.gmweb.GmWebApplication;
import com.gmweb.identity.store.BusinessUserIdentityStore;
import com.gmweb.identity.store.BusinessUserIdentityStore.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_IDENTITY_D03_PORT", matches = ".+")
class MysqlIdentityStoreMigrationGateTest {
  private static final String EMPTY = "gm_identity_r7_d04_empty";
  private static final String UPGRADE = "gm_identity_r7_d04_upgrade";
  private static final String ROLE = "'r7_d04_runtime'@'%'";
  private static final String DEFINER = "'gm_identity_def'@'%'";
  private static final String COLUMNS =
      "id,username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version";
  private static final String OLD_UPDATE =
      "username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version";
  @TempDir Path launcher;

  @Test
  void migrateAndStartMysqlWithoutH2() throws Exception {
    String port = System.getenv("GM_IDENTITY_D03_PORT");
    assertNotNull(port);
    assertTrue(port.matches("[0-9]{1,5}"));
    String server = "jdbc:mysql://127.0.0.1:" + port + "/";
    Path secrets = Path.of(System.getenv("GM_IDENTITY_MYSQL_SECRETS"));
    String installer = Files.readString(secrets.resolve("root-password.txt")).strip();
    String runtime = UUID.randomUUID().toString();
    try (Connection admin = DriverManager.getConnection(server, "root", installer)) {
      assertEquals("Y", value(admin, "SELECT account_locked FROM mysql.user WHERE user='gm_identity_def' AND host='%'"));
      execute(admin, "CREATE DATABASE " + EMPTY);
      execute(admin, "CREATE DATABASE " + UPGRADE);
      flyway(server + EMPTY, installer, "57").migrate();
      flyway(server + EMPTY, installer, "57").validate();
      System.out.println("MySQL empty migration and fresh Flyway validate succeeded");
      flyway(server + UPGRADE, installer, "56").migrate();
      try (Connection upgrade = DriverManager.getConnection(server + UPGRADE, "root", installer)) {
        execute(upgrade, "INSERT INTO users(id,username,password,role,enabled,tenant_id) VALUES"
            + "(901,'identity-fixture','unused','OPERATOR',TRUE,1),(902,'identity-failure','unused','OPERATOR',TRUE,1)");
      }
      flyway(server + UPGRADE, installer, "57").migrate();
      flyway(server + UPGRADE, installer, "57").validate();
      System.out.println("MySQL V56 populated upgrade and fresh Flyway validate succeeded");

      try (PreparedStatement create = admin.prepareStatement("CREATE USER " + ROLE + " IDENTIFIED BY ?")) {
        create.setString(1, runtime);
        create.execute();
      } catch (SQLException exception) {
        throw new SQLException("isolated runtime role creation failed", exception.getSQLState(), exception.getErrorCode());
      }
      installGrants(admin, UPGRADE);
      // Persist dedicated test-only credentials without altering the existing D03 credentials.
      Files.writeString(secrets.resolve("r7-d04-runtime-password.txt"), runtime, java.nio.file.StandardOpenOption.CREATE_NEW,
          java.nio.file.StandardOpenOption.WRITE);
      verifyFailureCommit(server + UPGRADE, installer, runtime);
      launchWithoutH2(server + UPGRADE, installer, runtime);
    }
  }

  private static void installGrants(Connection admin, String db) throws SQLException {
    execute(admin, "GRANT SELECT(id,tenant_id,business_incarnation),UPDATE(business_incarnation),TRIGGER ON "
        + db + ".users TO " + DEFINER);
    execute(admin, "GRANT SELECT(incarnation,tenant_id),INSERT(incarnation,tenant_id) ON "
        + db + ".business_user_incarnation_registry TO " + DEFINER);
    execute(admin, "GRANT EXECUTE ON PROCEDURE " + db + ".gm_identity_v4_next TO " + DEFINER);
    execute(admin, "GRANT EXECUTE ON PROCEDURE " + db + ".gm_identity_assign_first TO " + DEFINER);
    execute(admin, "GRANT SELECT,INSERT(" + COLUMNS + "),UPDATE(" + OLD_UPDATE + ") ON " + db + ".users TO " + ROLE);
    execute(admin, "GRANT SELECT ON " + db + ".business_user_incarnation_registry TO " + ROLE);
    execute(admin, "GRANT EXECUTE ON PROCEDURE " + db + ".gm_identity_assign_first TO " + ROLE);
  }

  private static void verifyFailureCommit(String url, String installer, String runtime) throws SQLException {
    try (Connection admin = DriverManager.getConnection(url, "root", installer);
         Connection writer = DriverManager.getConnection(url, "r7_d04_runtime", runtime)) {
      execute(admin, """
          CREATE TRIGGER d04_failure AFTER UPDATE ON users FOR EACH ROW
          BEGIN
            IF NEW.id=902 AND OLD.business_incarnation IS NULL AND NEW.business_incarnation IS NOT NULL THEN
              IF EXISTS (SELECT 1 FROM business_user_incarnation_registry
                  WHERE incarnation=NEW.business_incarnation AND tenant_id=NEW.tenant_id) THEN
                SIGNAL SQLSTATE '45001' SET MESSAGE_TEXT='test failure after registry';
              ELSE
                SIGNAL SQLSTATE '45002' SET MESSAGE_TEXT='test registry missing';
              END IF;
            END IF;
          END
          """);
      assertEquals("NONE", value(writer, "SELECT CURRENT_ROLE()"));
      assertEquals("2", value(writer, "SELECT COUNT(*) FROM users WHERE business_incarnation IS NULL"));
      writer.setAutoCommit(false);
      SQLException failure = assertThrows(SQLException.class,
          () -> execute(writer, "CALL gm_identity_assign_first(1,902,@d04_result)"));
      assertEquals("45001", failure.getSQLState());
      try {
        writer.commit();
        System.out.println("MySQL V57: post-registration SQLSTATE=45001; commit succeeded");
      } catch (SQLException exception) {
        System.out.println("MySQL V57: commit rejected SQLSTATE=" + exception.getSQLState());
      }
      try (Connection reader = DriverManager.getConnection(url, "r7_d04_runtime", runtime)) {
        assertEquals("2", value(reader, "SELECT COUNT(*) FROM users"));
        assertEquals("0", value(reader, "SELECT COUNT(*) FROM users WHERE business_incarnation IS NOT NULL"));
        assertEquals("0", value(reader, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
      }
    }
  }

  private void launchWithoutH2(String url, String installer, String runtime) throws Exception {
    String classpath = System.getProperty("surefire.test.class.path");
    assertNotNull(classpath);
    String filtered = Arrays.stream(classpath.split(Pattern.quote(java.io.File.pathSeparator)))
        .filter(entry -> !Path.of(entry).getFileName().toString().matches("h2-.*\\.jar"))
        .map(entry -> entry.replace('\\', '/'))
        .collect(Collectors.joining(java.io.File.pathSeparator));
    assertNotEquals(classpath.replace('\\', '/'), filtered);
    Path args = launcher.resolve("mysql-classpath.args");
    Files.writeString(args, "-cp \"" + filtered + "\"\n" + Startup.class.getName() + "\n");
    Path log = Path.of(System.getProperty("user.dir"), "target-identity-store-r7-d04", "mysql-no-h2.log");
    ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "@" + args.toAbsolutePath()).redirectErrorStream(true).redirectOutput(log.toFile());
    builder.environment().put("D04_MYSQL_URL", url);
    builder.environment().put("D04_MYSQL_INSTALLER", installer);
    builder.environment().put("D04_MYSQL_RUNTIME", runtime);
    Process child = builder.start();
    try {
      assertTrue(child.waitFor(90, TimeUnit.SECONDS), "MySQL startup timed out");
      assertEquals(0, child.exitValue(), "MySQL no-H2 startup or transaction gate failed");
      assertTrue(Files.readString(log).contains("MySQL startup without H2 and owner rollback succeeded"));
      System.out.println("MySQL startup without H2 and owner rollback succeeded");
    } finally {
      if (child.isAlive()) child.destroyForcibly();
    }
  }

  public static final class Startup {
    public static void main(String[] args) throws Exception {
      try {
        Class.forName("org.h2.Driver");
        throw new AssertionError("H2 driver was present");
      } catch (ClassNotFoundException expected) {
        // Actual runtime classpath excludes H2.
      }
      String url = System.getenv("D04_MYSQL_URL");
      String runtime = System.getenv("D04_MYSQL_RUNTIME");
      System.setProperty("spring.datasource.password", runtime);
      System.setProperty("spring.flyway.password", System.getenv("D04_MYSQL_INSTALLER"));
      try (var context = SpringApplication.run(GmWebApplication.class, "--spring.profiles.active=dev",
          "--server.port=0", "--spring.datasource.url=" + url, "--spring.datasource.username=r7_d04_runtime",
          "--spring.flyway.url=" + url, "--spring.flyway.user=root",
          "--app.scheduler.enabled=false", "--app.scheduler.recovery.enabled=false",
          "--app.data-platform.worker.enabled=false", "--app.demo-data.enabled=false",
          "--app.bootstrap-admin.enabled=false")) {
        BusinessUserIdentityStore store = context.getBean(BusinessUserIdentityStore.class);
        TransactionTemplate owner = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        assertThrows(RuntimeException.class, () -> store.assignFirst(1, 901));
        owner.executeWithoutResult(status -> {
          assertEquals(Result.ASSIGNED, store.assignFirst(1, 901));
          status.setRollbackOnly();
        });
        try (Connection observer = DriverManager.getConnection(url, "r7_d04_runtime", runtime)) {
          assertEquals("0", value(observer, "SELECT COUNT(*) FROM business_user_incarnation_registry"));
        }
        owner.executeWithoutResult(status -> assertEquals(Result.ASSIGNED, store.assignFirst(1, 901)));
        owner.executeWithoutResult(status -> assertEquals(Result.ALREADY_ASSIGNED, store.assignFirst(1, 901)));
        System.out.println("MySQL startup without H2 and owner rollback succeeded");
      }
    }
  }

  private static Flyway flyway(String url, String installer, String target) {
    return Flyway.configure().dataSource(url, "root", installer)
        .locations("classpath:db/migration", "classpath:db/vendor/mysql").target(target).load();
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
