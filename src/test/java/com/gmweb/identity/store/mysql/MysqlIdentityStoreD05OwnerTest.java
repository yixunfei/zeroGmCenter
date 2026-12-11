package com.gmweb.identity.store.mysql;

import static org.junit.jupiter.api.Assertions.*;

import com.gmweb.GmWebApplication;
import com.gmweb.identity.store.BusinessUserIdentityStore;
import com.gmweb.model.User;
import jakarta.persistence.EntityManagerFactory;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** A rollback-only continuation on the retained, dedicated D04 upgrade fixture. */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_IDENTITY_D03_PORT", matches = ".+")
class MysqlIdentityStoreD05OwnerTest {
  private static final String SCHEMA = "gm_identity_r7_d04_upgrade";
  private static final String RUNTIME = "r7_d04_runtime";
  private static final long USER = 903L;

  @TempDir Path launcher;

  @Test void startsWithoutH2AndRollsBackAssignmentInAnExistingMysqlTransaction() throws Exception {
    String classpath = System.getProperty("surefire.test.class.path");
    assertNotNull(classpath);
    String filtered = Arrays.stream(classpath.split(Pattern.quote(File.pathSeparator)))
        .filter(entry -> !Path.of(entry).getFileName().toString().matches("h2-.*\\.jar"))
        .map(entry -> entry.replace('\\', '/'))
        .collect(Collectors.joining(File.pathSeparator));
    assertNotEquals(classpath.replace('\\', '/'), filtered, "H2 jar must be removed from the child's classpath");
    Path args = launcher.resolve("mysql-no-h2.args");
    Files.writeString(args, "-cp \"" + filtered + "\"\n" + Startup.class.getName() + "\n");
    Path testClasses = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
    Path log = testClasses.getParent().resolve("mysql-no-h2.log");
    Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "@" + args.toAbsolutePath()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    try {
      assertTrue(child.waitFor(90, TimeUnit.SECONDS), "MySQL startup timed out");
      assertEquals(0, child.exitValue(), "MySQL no-H2 startup or owner rollback failed");
      assertTrue(Files.readString(log).contains("D05 MySQL: no H2 jar, owner rollback verified"));
      System.out.println("D05 MySQL: child exited 0, no H2 jar and owner rollback verified");
    } finally {
      if (child.isAlive()) {
        child.destroyForcibly();
        assertTrue(child.waitFor(10, TimeUnit.SECONDS), "MySQL startup child did not terminate");
      }
    }
  }

  public static final class Startup {
    public static void main(String[] args) throws Exception {
      assertThrows(ClassNotFoundException.class, () -> Class.forName("org.h2.Driver"));
      String port = System.getenv("GM_IDENTITY_D03_PORT");
      assertNotNull(port);
      assertTrue(port.matches("[0-9]{1,5}"));
      String url = "jdbc:mysql://127.0.0.1:" + port + "/" + SCHEMA;
      Path secrets = Path.of(System.getenv("GM_IDENTITY_MYSQL_SECRETS"));
      String runtime = Files.readString(secrets.resolve("r7-d04-runtime-password.txt")).strip();
      System.setProperty("spring.datasource.password", runtime);
      System.setProperty("spring.flyway.password", Files.readString(secrets.resolve("root-password.txt")).strip());
      try (Connection observer = DriverManager.getConnection(url, RUNTIME, runtime)) {
        assertEquals(SCHEMA, value(observer, "SELECT DATABASE()"));
        assertEquals("NONE", value(observer, "SELECT CURRENT_ROLE()"));
        assertEquals("1", value(observer, "SELECT COUNT(*) FROM users WHERE id=" + USER
            + " AND username='d04-legacy' AND business_incarnation IS NULL"));
        String version = observer.getMetaData().getDatabaseProductVersion();
        assertTrue(version.startsWith("8.4."));
        State baseline = state(observer);
        try (var context = SpringApplication.run(GmWebApplication.class, "--spring.profiles.active=dev",
            "--server.address=127.0.0.1", "--server.port=0",
            "--spring.datasource.url=" + url, "--spring.datasource.username=" + RUNTIME,
            "--spring.flyway.url=" + url, "--spring.flyway.user=root",
            "--app.scheduler.enabled=false", "--app.scheduler.recovery.enabled=false",
            "--app.data-platform.worker.enabled=false", "--app.demo-data.enabled=false",
            "--app.federation-demo.enabled=false", "--app.bootstrap-admin.enabled=false")) {
          var em = SharedEntityManagerCreator.createSharedEntityManager(context.getBean(EntityManagerFactory.class));
          var store = context.getBean(BusinessUserIdentityStore.class);
          var owner = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
          owner.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
          assertThrows(OwnerFailure.class, () -> owner.executeWithoutResult(status -> {
            Session session = em.unwrap(Session.class);
            String id = session.doReturningWork(c -> value(c, "SELECT CONNECTION_ID()"));
            assertEquals("REPEATABLE-READ", session.doReturningWork(c -> value(c, "SELECT @@transaction_isolation")));
            em.find(User.class, USER).setFailedLoginAttempts(baseline.attempts() + 1);
            assertEquals(BusinessUserIdentityStore.Result.ASSIGNED, store.assignFirst(1, USER));
            session.doWork(connection -> {
              assertEquals(id, value(connection, "SELECT CONNECTION_ID()"));
              assertEquals(new State(baseline.users(), baseline.assigned() + 1, baseline.registrations() + 1,
                  baseline.attempts() + 1, 1), state(connection));
              assertEquals(baseline, state(observer));
            });
            throw new OwnerFailure();
          }));
          assertEquals(baseline, state(observer));
        }
        System.out.printf("D05 MySQL: no H2 jar, owner rollback verified, version=%s, retained counts=%d/%d/%d%n",
            version, baseline.users(), baseline.assigned(), baseline.registrations());
      }
    }
  }

  private record State(int users, int assigned, int registrations, int attempts, int fixtureIdentity) {}

  private static State state(Connection connection) throws SQLException {
    return new State(number(connection, "SELECT COUNT(*) FROM users"),
        number(connection, "SELECT COUNT(*) FROM users WHERE business_incarnation IS NOT NULL"),
        number(connection, "SELECT COUNT(*) FROM business_user_incarnation_registry"),
        number(connection, "SELECT failed_login_attempts FROM users WHERE id=" + USER),
        number(connection, "SELECT COUNT(*) FROM users WHERE id=" + USER + " AND business_incarnation IS NOT NULL"));
  }

  private static int number(Connection connection, String sql) throws SQLException {
    return Integer.parseInt(value(connection, sql));
  }

  private static String value(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      assertTrue(rows.next());
      return rows.getString(1);
    }
  }

  private static final class OwnerFailure extends RuntimeException {}
}
