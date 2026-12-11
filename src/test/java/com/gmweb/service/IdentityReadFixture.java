package com.gmweb.service;

import com.gmweb.identity.store.BusinessUserIdentityReader;
import com.gmweb.identity.store.BusinessUserIdentityStore;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.AuthorizationService;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.io.ByteArrayInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.hibernate.Session;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

/** Formal Flyway migration, isolated installer and restricted Spring/JPA runtime. */
final class IdentityReadFixture implements AutoCloseable {
  @Configuration(proxyBeanMethods = false) @EnableTransactionManagement static class Transactions {}

  final boolean mysql;
  final String url, runtime, secret, schema;
  final Connection admin;
  final HikariDataSource pool;
  final TracedDataSource source;
  final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
  final EntityManager em;
  final JpaTransactionManager tx;
  final JdbcTemplate jdbc;
  final TenantApprovalRouteRegistry routes = new TenantApprovalRouteRegistry("");
  final AtomicInteger anchorSession = new AtomicInteger(), authSession = new AtomicInteger(), identitySession = new AtomicInteger();
  final AtomicInteger identityReads = new AtomicInteger(), isolation = new AtomicInteger();
  volatile Runnable afterAuthorization;
  volatile Runnable beforeAuthorization, beforeIdentity;
  volatile boolean failAuthorization, failIdentity;
  final LegacyApprovalRecipientResolver resolver;
  final LegacyApprovalObservationResult observation;
  int revision;

  IdentityReadFixture(boolean mysql) throws Exception { this(mysql, false); }

  IdentityReadFixture(boolean mysql, boolean forceReadCommittedPool) throws Exception {
    this.mysql = mysql;
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    runtime = "idread_" + suffix;
    secret = UUID.randomUUID() + "!" + UUID.randomUUID();
    String installer;
    if (mysql) {
      String port = System.getenv("GM_IDENTITY_D03_PORT");
      if (port == null || !port.matches("[0-9]{1,5}")) throw new IllegalStateException("isolated MySQL port required");
      Path secrets = Path.of(System.getenv("GM_IDENTITY_MYSQL_SECRETS"));
      installer = Files.readString(secrets.resolve("root-password.txt")).strip();
      Files.writeString(secrets.resolve("read-d01-" + suffix + "-runtime-password.txt"), secret,
          StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      String base = "jdbc:mysql://127.0.0.1:" + port + "/";
      schema = "gm_identity_read_d01_" + suffix;
      try (Connection root = DriverManager.getConnection(base, "root", installer); var statement = root.createStatement()) {
        statement.execute("CREATE DATABASE `" + schema + "`");
        try (var create = root.prepareStatement("CREATE USER '" + runtime + "'@'%' IDENTIFIED BY ?")) {
          create.setString(1, secret); create.execute();
        }
      }
      url = base + schema;
      admin = DriverManager.getConnection(url, "root", installer);
    } else {
      installer = "";
      schema = "memory";
      url = "jdbc:h2:mem:read_d01_" + suffix + ";MODE=MySQL;LOCK_TIMEOUT=15000";
      admin = DriverManager.getConnection(url, "sa", "");
    }
    Flyway.configure().dataSource(url, mysql ? "root" : "sa", installer)
        .locations("classpath:db/migration", "classpath:db/vendor/" + (mysql ? "mysql" : "h2"))
        .load().migrate();
    installPrivileges();
    execute("INSERT INTO tenants(id,tenant_key,name) VALUES(2,'read-d01-other','other')");
    execute("INSERT INTO scheduled_jobs(id,tenant_id,job_key,name,task_type,target_ref,cron_expression) "
        + "VALUES(910,1,'read-d01','read test','EXPORT','internal','0 * * * * *')");
    execute("INSERT INTO scheduled_job_runs(id,tenant_id,job_id,status,idempotency_key) "
        + "VALUES(911,1,910,'UNKNOWN','read-d01')");

    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(url); config.setUsername(runtime); config.setPassword(secret);
    if (forceReadCommittedPool) config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
    config.setMaximumPoolSize(4); config.setMinimumIdle(0); config.setConnectionTimeout(5000);
    pool = new HikariDataSource(config);
    source = new TracedDataSource(pool);
    context.register(Transactions.class);
    context.registerBean(LocalContainerEntityManagerFactoryBean.class, this::factory);
    context.registerBean(JpaTransactionManager.class, () -> {
      var manager = new JpaTransactionManager(context.getBean(EntityManagerFactory.class));
      manager.setDataSource(source); manager.setJpaDialect(new HibernateJpaDialect()); return manager;
    });
    context.registerBean(EntityManager.class, () ->
        SharedEntityManagerCreator.createSharedEntityManager(context.getBean(EntityManagerFactory.class)));
    context.registerBean(BusinessUserIdentityStore.class);
    context.refresh();
    em = context.getBean(EntityManager.class); tx = context.getBean(JpaTransactionManager.class);
    jdbc = new JdbcTemplate(source);
    var repositories = new JpaRepositoryFactory(em);
    var users = repositories.getRepository(UserRepository.class);
    var authorization = new AuthorizationService(users, repositories.getRepository(TenantMemberRepository.class),
        repositories.getRepository(MemberRoleAssignmentRepository.class), repositories.getRepository(RoleRepository.class),
        repositories.getRepository(RolePermissionRepository.class), repositories.getRepository(PermissionRepository.class),
        repositories.getRepository(ResourceScopeRepository.class)) {
      @Override public boolean hasForRecipient(Authentication auth, String permission, long tenant, long user) {
        if (failAuthorization) throw new IllegalStateException("sensitive authorization fault");
        Runnable before = beforeAuthorization;
        if (before != null) before.run();
        boolean allowed = super.hasForRecipient(auth, permission, tenant, user);
        authSession.set(session());
        Runnable action = afterAuthorization;
        if (action != null) action.run();
        return allowed;
      }
    };
    var identities = new BusinessUserIdentityReader(em, source) {
      @Override public String readEligible(Dialect dialect, long tenant, long user) {
        identityReads.incrementAndGet(); identitySession.set(session());
        if (failIdentity) throw new IllegalStateException("sensitive identity fault");
        Runnable before = beforeIdentity;
        if (before != null) before.run();
        return super.readEligible(dialect, tenant, user);
      }
    };
    var parents = new LegacyApprovalObservationStore(jdbc) {
      @Override public java.util.Optional<Parent> parent(long tenant, long run) {
        anchorSession.set(jdbc.queryForObject(mysql ? "SELECT CONNECTION_ID()" : "CALL SESSION_ID()", Integer.class));
        return super.parent(tenant, run);
      }
    };
    var reads = new LegacyExportApprovalReadStore(jdbc, context.getBean(EntityManagerFactory.class));
    context.registerBean(LegacyApprovalObservationReader.class, () -> new LegacyApprovalObservationReader(reads, parents));
    context.registerBean(LegacyApprovalEventObserver.class,
        () -> new LegacyApprovalEventObserver(context.getBean(LegacyApprovalObservationReader.class)));
    context.registerBean(LegacyApprovalRecipientReader.class, () -> new LegacyApprovalRecipientReader(
        context.getBean(LegacyApprovalObservationReader.class), reads, routes,
        repositories.getRepository(TenantRepository.class), users, authorization, identities));
    context.registerBean(LegacyApprovalRecipientResolver.class,
        () -> new LegacyApprovalRecipientResolver(context.getBean(LegacyApprovalRecipientReader.class)));
    resolver = context.getBean(LegacyApprovalRecipientResolver.class);
    var hint = new LegacyApprovalHint(1, LegacyApprovalHint.Kind.PARENT_UNKNOWN, null, 911L, 910L,
        null, LegacyApprovalHint.Change.UPDATED_ONE, LegacyApprovalHint.Outcome.UNKNOWN);
    observation = context.getBean(LegacyApprovalEventObserver.class).observe(hint);
    if (observation.observation() == null) throw new IllegalStateException("fixture anchor missing");
    System.out.println("READ-D01 " + (mysql ? "MySQL schema=" + schema + " runtime=" + runtime : "H2 isolated V57"));
  }

  private void installPrivileges() throws SQLException {
    if (mysql) {
      String definer = "'gm_identity_def'@'%'", user = "'" + runtime + "'@'%'";
      execute("GRANT SELECT(id,tenant_id,business_incarnation),UPDATE(business_incarnation),TRIGGER ON " + schema + ".users TO " + definer);
      execute("GRANT SELECT(incarnation,tenant_id),INSERT(incarnation,tenant_id) ON " + schema + ".business_user_incarnation_registry TO " + definer);
      execute("GRANT EXECUTE ON PROCEDURE " + schema + ".gm_identity_v4_next TO " + definer);
      execute("GRANT EXECUTE ON PROCEDURE " + schema + ".gm_identity_assign_first TO " + definer);
      execute("GRANT SELECT,INSERT(id,username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version),"
          + "UPDATE(username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version) ON " + schema + ".users TO " + user);
      execute("GRANT SELECT ON " + schema + ".business_user_incarnation_registry TO " + user);
      execute("GRANT EXECUTE ON PROCEDURE " + schema + ".gm_identity_assign_first TO " + user);
    } else {
      execute("CREATE USER " + runtime + " PASSWORD '" + secret + "'");
      execute("GRANT SELECT,INSERT,UPDATE ON users TO " + runtime);
      execute("GRANT SELECT,INSERT ON business_user_identity TO " + runtime);
      execute("GRANT SELECT,INSERT ON business_user_incarnation_registry TO " + runtime);
    }
    for (String table : List.of("tenants", "scheduled_jobs", "scheduled_job_runs", "export_jobs", "tenant_members",
        "member_role_assignments", "roles", "role_permissions", "permissions", "resource_scopes")) grantSelect(table);
  }

  void grantSelect(String table) throws SQLException {
    execute("GRANT SELECT ON " + qualified(table) + " TO " + account());
  }
  void revokeSelect(String table) throws SQLException {
    execute("REVOKE SELECT ON " + qualified(table) + " FROM " + account());
  }
  private String qualified(String table) { return mysql ? schema + "." + table : table; }
  private String account() { return mysql ? "'" + runtime + "'@'%'" : runtime; }

  private LocalContainerEntityManagerFactoryBean factory() {
    var factory = new LocalContainerEntityManagerFactoryBean();
    factory.setDataSource(source); factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
    factory.setManagedTypes(PersistenceManagedTypes.of(User.class.getName(), Tenant.class.getName(),
        TenantMember.class.getName(), MemberRoleAssignment.class.getName(), Role.class.getName(),
        RolePermission.class.getName(), Permission.class.getName(), ResourceScope.class.getName()));
    factory.getJpaPropertyMap().put("hibernate.physical_naming_strategy",
        "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy");
    return factory;
  }

  void seed(long id, long tenant) throws SQLException {
    try (var statement = admin.prepareStatement("INSERT INTO users(id,username,password,role,enabled,tenant_id) "
        + "VALUES(?,?,'fixture','OPERATOR',TRUE,?)")) {
      statement.setLong(1, id); statement.setString(2, "read-d01-" + id); statement.setLong(3, tenant);
      statement.executeUpdate();
    }
  }
  void assign(long tenant, long id) {
    if (!mysql) {
      try (Connection connection = pool.getConnection()) {
        connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        connection.setAutoCommit(false);
        if (new com.gmweb.identity.store.h2.H2IdentityStore().assignFirst(connection, tenant, id)
            != com.gmweb.identity.store.h2.H2IdentityStore.Result.ASSIGNED)
          throw new IllegalStateException("fixture assignment failed");
        connection.commit();
        return;
      } catch (SQLException failure) { throw new IllegalStateException("fixture assignment failed"); }
    }
    var template = new TransactionTemplate(tx);
    template.setIsolationLevel(Connection.TRANSACTION_READ_COMMITTED);
    template.executeWithoutResult(s -> {
      if (context.getBean(BusinessUserIdentityStore.class).assignFirst(tenant, id) != BusinessUserIdentityStore.Result.ASSIGNED)
        throw new IllegalStateException("fixture assignment failed");
    });
  }
  void configure(long... ids) {
    StringBuilder yaml = new StringBuilder("legacyApprovalEvents: {enabled: true, tenants: {'1': {enabled: true, revision: r")
        .append(++revision).append(", users: {");
    for (int i = 0; i < ids.length; i++) {
      if (i > 0) yaml.append(", ");
      yaml.append("'").append(ids[i]).append("': {targetRef: internal-").append(ids[i]).append(", channel: PRIVATE_IM}");
    }
    yaml.append("}}}}");
    routes.replace(new ByteArrayInputStream(yaml.toString().getBytes(StandardCharsets.UTF_8)));
  }
  void disableRoute() {
    routes.replace(new ByteArrayInputStream("legacyApprovalEvents: {enabled: false}".getBytes(StandardCharsets.UTF_8)));
  }
  LegacyApprovalRecipientReader.RoutePreparation prepare() {
    source.track.set(true);
    try { return resolver.prepareRoute(observation); }
    finally { source.track.remove(); }
  }
  int session() {
    return em.unwrap(Session.class).doReturningWork(c -> {
      isolation.set(c.getTransactionIsolation());
      try (var statement = c.createStatement(); var rows = statement.executeQuery(mysql ? "SELECT CONNECTION_ID()" : "CALL SESSION_ID()")) {
        if (!rows.next()) throw new SQLException("session unavailable");
        return rows.getInt(1);
      }
    });
  }
  void execute(String sql) throws SQLException { try (var statement = admin.createStatement()) { statement.execute(sql); } }
  @Override public void close() throws Exception { try { context.close(); } finally { try { pool.close(); } finally { admin.close(); } } }

  static final class TracedDataSource extends DelegatingDataSource {
    final ThreadLocal<Boolean> track = new ThreadLocal<>();
    final List<String> writes = new CopyOnWriteArrayList<>();
    final List<String> locks = new CopyOnWriteArrayList<>();
    final AtomicInteger permissionQueries = new AtomicInteger(), identityQueries = new AtomicInteger();
    final java.util.concurrent.atomic.AtomicBoolean failIsolationReset = new java.util.concurrent.atomic.AtomicBoolean();
    final AtomicBoolean failAutoCommitReset = new AtomicBoolean();
    TracedDataSource(DataSource target) { super(target); }
    @Override public Connection getConnection() throws SQLException { return wrap(super.getConnection()); }
    @Override public Connection getConnection(String username, String password) throws SQLException {
      return wrap(super.getConnection(username, password));
    }
    private Connection wrap(Connection connection) {
      AtomicBoolean committed = new AtomicBoolean();
      return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
          (proxy, method, args) -> {
            if (method.getName().equals("setAutoCommit")) {
              if (Boolean.FALSE.equals(args[0])) committed.set(false);
              else if (committed.get() && failAutoCommitReset.compareAndSet(true, false))
                throw new SQLException("private auto-commit reset failure");
            }
            if (method.getName().equals("setTransactionIsolation") && args != null && args.length == 1
                && Integer.valueOf(Connection.TRANSACTION_READ_COMMITTED).equals(args[0])
                && failIsolationReset.compareAndSet(true, false)) throw new SQLException("private reset failure");
            if (Boolean.TRUE.equals(track.get()) && args != null && args.length > 0 && args[0] instanceof String sql
                && (method.getName().equals("prepareStatement") || method.getName().equals("prepareCall"))) record(sql);
            try {
              Object result = method.invoke(connection, args);
              if (method.getName().equals("commit")) committed.set(true);
              if (method.getName().equals("createStatement") && result instanceof java.sql.Statement statement)
                return Proxy.newProxyInstance(java.sql.Statement.class.getClassLoader(),
                    new Class<?>[] {java.sql.Statement.class}, (p, m, a) -> {
                      if (Boolean.TRUE.equals(track.get()) && a != null && a.length > 0 && a[0] instanceof String sql
                          && m.getName().startsWith("execute")) record(sql);
                      try { return m.invoke(statement, a); }
                      catch (InvocationTargetException e) { throw e.getCause(); }
                    });
              return result;
            }
            catch (InvocationTargetException e) { throw e.getCause(); }
          });
    }
    private void record(String sql) {
      String normalized = sql.stripLeading().toUpperCase(java.util.Locale.ROOT);
      if (normalized.contains(" FROM PERMISSIONS ")) permissionQueries.incrementAndGet();
      if (normalized.contains("JOIN BUSINESS_USER_INCARNATION_REGISTRY")) identityQueries.incrementAndGet();
      if (normalized.startsWith("INSERT ") || normalized.startsWith("UPDATE ") || normalized.startsWith("DELETE ")
          || normalized.startsWith("MERGE ") || normalized.startsWith("CALL GM_IDENTITY")) writes.add("write statement");
      if (normalized.contains(" FOR UPDATE") || normalized.contains(" FOR SHARE")
          || normalized.contains(" LOCK IN SHARE MODE")) locks.add("locking read");
    }
  }
}
