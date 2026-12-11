package com.gmweb.identity.store.h2;

import static org.junit.jupiter.api.Assertions.*;

import com.gmweb.identity.store.BusinessUserIdentityStore;
import com.gmweb.model.User;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.h2.engine.SessionLocal;
import org.h2.jdbc.JdbcConnection;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** V57 installer and a separate restricted, resource-local Hibernate owner. */
final class H2IdentityStoreFixture implements AutoCloseable {
  static final int WAIT_SECONDS = 8;
  static final String RUNTIME = "d05_runtime";
  static final String BINDING = "business_user_identity";
  static final String REGISTRY = "business_user_incarnation_registry";
  static final String INSERT_USER =
      "INSERT INTO users(id, username, password, role, enabled, tenant_id) VALUES ";

  @Configuration(proxyBeanMethods = false)
  @EnableTransactionManagement
  static class Transactions {}

  private final String url = "jdbc:h2:mem:d05_" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=16000";
  private final String password = UUID.randomUUID().toString();
  private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
  final Connection installer;
  final HikariDataSource pool;
  final EntityManager em;
  final BusinessUserIdentityStore store;
  private final JpaTransactionManager manager;

  H2IdentityStoreFixture(boolean snapshotPoolDefault) throws Exception {
    installer = DriverManager.getConnection(url, "sa", "");
    try {
      Flyway.configure().dataSource(url, "sa", "")
          .locations("classpath:db/migration", "classpath:db/vendor/h2").load().migrate();
      createUser(RUNTIME, password);
      grantRuntime(RUNTIME);
      execute(installer, "GRANT INSERT ON " + REGISTRY + " TO " + RUNTIME);

      HikariConfig config = new HikariConfig();
      // Hikari records the driver's default before running its own connection-init SQL.
      config.setJdbcUrl(snapshotPoolDefault
          ? url + ";INIT=SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL SNAPSHOT" : url);
      config.setUsername(RUNTIME);
      config.setPassword(password);
      config.setMaximumPoolSize(2);
      config.setMinimumIdle(0);
      config.setConnectionTimeout(3000);
      context.register(Transactions.class);
      context.registerBean(HikariDataSource.class, () -> new HikariDataSource(config),
          definition -> definition.setDestroyMethodName("close"));
      context.registerBean(LocalContainerEntityManagerFactoryBean.class, this::entityManagerFactory);
      context.registerBean(JpaTransactionManager.class,
          () -> new JpaTransactionManager(context.getBean(EntityManagerFactory.class)));
      context.registerBean(EntityManager.class,
          () -> SharedEntityManagerCreator.createSharedEntityManager(context.getBean(EntityManagerFactory.class)));
      context.registerBean(BusinessUserIdentityStore.class);
      context.refresh();
      manager = context.getBean(JpaTransactionManager.class);
      pool = context.getBean(HikariDataSource.class);
      em = context.getBean(EntityManager.class);
      store = context.getBean(BusinessUserIdentityStore.class);
      assertTrue(AopUtils.isAopProxy(store));
    } catch (Exception | Error failure) {
      close();
      throw failure;
    }
  }

  private LocalContainerEntityManagerFactoryBean entityManagerFactory() {
    LocalContainerEntityManagerFactoryBean factory = new LocalContainerEntityManagerFactoryBean();
    factory.setDataSource(context.getBean(HikariDataSource.class));
    factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
    factory.setManagedTypes(PersistenceManagedTypes.of(User.class.getName()));
    return factory;
  }

  <T> T owner(int isolation, TransactionCallback<T> callback) {
    TransactionTemplate transaction = new TransactionTemplate(manager);
    transaction.setIsolationLevel(isolation);
    return transaction.execute(callback);
  }

  <T> T work(ReturningWork<T> work) {
    return em.unwrap(Session.class).doReturningWork(work);
  }

  Connection runtime() throws SQLException {
    return connect(RUNTIME, password);
  }

  Connection connect(String user, String secret) throws SQLException {
    return DriverManager.getConnection(url, user, secret);
  }

  void createUser(String user, String secret) throws SQLException {
    try {
      execute(installer, "CREATE USER " + user + " PASSWORD '" + secret + "'");
    } catch (SQLException failure) {
      throw new SQLException("Isolated account creation failed", failure.getSQLState());
    }
  }

  void grantRuntime(String user) throws SQLException {
    execute(installer, "GRANT SELECT, INSERT, UPDATE ON users TO " + user);
    execute(installer, "GRANT SELECT, INSERT ON " + BINDING + " TO " + user);
    execute(installer, "GRANT SELECT ON " + REGISTRY + " TO " + user);
  }

  void seed(long user) throws SQLException {
    try (Connection connection = runtime()) {
      insertUser(connection, user, 1, "d05-" + user);
    }
  }

  static void insertUser(Connection connection, long user, long tenant, String name) throws SQLException {
    try (var statement = connection.prepareStatement(INSERT_USER + "(?, ?, 'fixture', 'OPERATOR', TRUE, ?)")) {
      statement.setLong(1, user);
      statement.setString(2, name);
      statement.setLong(3, tenant);
      assertEquals(1, statement.executeUpdate());
    }
  }

  static SessionLocal physical(Connection connection) throws SQLException {
    return (SessionLocal) connection.unwrap(JdbcConnection.class).getSession();
  }

  static int bindings(Connection connection, long user) throws SQLException {
    return scalar(connection, "SELECT COUNT(*) FROM " + BINDING + " WHERE user_id=" + user);
  }

  static String incarnation(Connection connection, long user) throws SQLException {
    return string(connection, "SELECT b.incarnation FROM " + BINDING + " b JOIN " + REGISTRY
        + " r ON r.incarnation=b.incarnation AND r.tenant_id=b.tenant_id WHERE b.user_id=" + user);
  }

  static int scalar(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      assertTrue(rows.next());
      return rows.getInt(1);
    }
  }

  static String string(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      return rows.next() ? rows.getString(1) : null;
    }
  }

  static void execute(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement()) { statement.execute(sql); }
  }

  void awaitBlocked(int holder, int waiter, String statementPrefix, Future<?> outcome) throws SQLException {
    String sql = """
        SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS
        WHERE SESSION_ID=? AND BLOCKER_ID=? AND SESSION_STATE='BLOCKED' AND UPPER(EXECUTING_STATEMENT) LIKE ?
        """;
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    try (var statement = installer.prepareStatement(sql)) {
      statement.setInt(1, waiter);
      statement.setInt(2, holder);
      statement.setString(3, statementPrefix + "%");
      do {
        try (var rows = statement.executeQuery()) {
          if (rows.next() && rows.getInt(1) == 1) {
            System.out.printf("D05 H2 lock observed: waiter=%d blocker=%d statement=%s%n",
                waiter, holder, statementPrefix);
            return;
          }
        }
        assertFalse(outcome.isDone(), "waiting transaction finished without a lock witness");
        Thread.yield();
      } while (System.nanoTime() < deadline);
    }
    fail("H2 did not report the expected BLOCKED session and statement");
  }

  static <T> T await(Future<T> outcome) {
    return assertDoesNotThrow(() -> outcome.get(WAIT_SECONDS, TimeUnit.SECONDS));
  }

  static void stop(ExecutorService worker) throws InterruptedException {
    worker.shutdownNow();
    assertTrue(worker.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), "test worker did not terminate");
  }

  @Override public void close() throws SQLException {
    try { context.close(); }
    finally { installer.close(); }
  }
}
