package com.gmweb.repo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.*;
import jakarta.persistence.EntityManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.SessionFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Small real JPA repositories and JDBC business projections, on H2 or an isolated MySQL schema. */
final class LegacyApprovalRecipientsFixture implements AutoCloseable {
  @Configuration @EnableTransactionManagement static class Transactions {}
  final boolean mysql;
  final StandardServiceRegistry registry;
  final SessionFactory factory;
  final JpaTransactionManager tx;
  final EntityManager em;
  final LegacyApprovalObservationFixture business;
  final ProbedReads reads;
  final List<String> observedPrincipals = new ArrayList<>();
  Runnable beforeAuthorization;
  final AnnotationConfigApplicationContext context;
  final TenantApprovalRouteRegistry routes;
  final LegacyApprovalRecipientResolver resolver;
  long owner, approver, operations, other, foreign, ownerMember, approverMember, ownerRole, approverRole,
      operationsRole, requestPermission, approvePermission, configPermission, ownerAssignment, scope;
  int revision;

  LegacyApprovalRecipientsFixture(boolean mysql) throws Exception {
    this(mysql, new TenantApprovalRouteRegistry(""));
  }

  LegacyApprovalRecipientsFixture(boolean mysql, TenantApprovalRouteRegistry routes) throws Exception {
    this.mysql = mysql;
    this.routes = routes;
    String url = "jdbc:h2:mem:recipients" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
    String user = "sa", password = "";
    if (mysql) {
      String descriptor = System.getenv("GM_PLATFORM_MYSQL");
      if (descriptor == null || descriptor.isBlank()) throw new IllegalStateException("MySQL descriptor required");
      var d = new ObjectMapper().readTree(Files.readString(Path.of(descriptor)));
      String admin = d.path("url").asText(); user = d.path("username").asText();
      password = Files.readString(Path.of(d.path("passwordFile").asText())).trim();
      String schema = "H20_RECIPIENTS_D01_" + Long.toUnsignedString(System.nanoTime(), 36);
      try (var c = DriverManager.getConnection(admin, user, password); var s = c.createStatement()) {
        s.execute("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        System.out.println("MYSQL server=" + c.getMetaData().getDatabaseProductVersion() + " retained_schema=" + schema);
      }
      url = admin.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + schema + "$2")
          + (admin.contains("?") ? "&" : "?")
          + "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    }
    var ds = new DriverManagerDataSource(url, user, password);
    registry = new StandardServiceRegistryBuilder().applySettings(new HibernateJpaVendorAdapter().getJpaPropertyMap())
        .applySetting("hibernate.connection.datasource", ds).applySetting("hibernate.hbm2ddl.auto", "create")
        .applySetting("hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy")
        .build();
    var metadata = new MetadataSources(registry);
    for (Class<?> type : List.of(User.class, Tenant.class, TenantMember.class, MemberRoleAssignment.class,
        Role.class, RolePermission.class, Permission.class, ResourceScope.class)) metadata.addAnnotatedClass(type);
    factory = metadata.buildMetadata().buildSessionFactory();
    tx = new JpaTransactionManager(factory); tx.setDataSource(ds); tx.setJpaDialect(new HibernateJpaDialect()); tx.afterPropertiesSet();
    em = SharedEntityManagerCreator.createSharedEntityManager(factory);
    var repositories = new JpaRepositoryFactory(em);
    var users = repositories.getRepository(UserRepository.class);
    var tenants = repositories.getRepository(TenantRepository.class);
    var authorization = new AuthorizationService(users, repositories.getRepository(TenantMemberRepository.class),
        repositories.getRepository(MemberRoleAssignmentRepository.class), repositories.getRepository(RoleRepository.class),
        repositories.getRepository(RolePermissionRepository.class), repositories.getRepository(PermissionRepository.class),
        repositories.getRepository(ResourceScopeRepository.class)) {
      @Override public boolean has(Authentication auth, String permission) {
        observe(auth);
        return super.has(auth, permission);
      }
      @Override public boolean hasForRecipient(Authentication auth, String permission, long tenant, long userId) {
        observe(auth);
        return super.hasForRecipient(auth, permission, tenant, userId);
      }
      private void observe(Authentication auth) {
        var tenant = com.gmweb.security.TenantContext.snapshot();
        if (auth != SecurityContextHolder.getContext().getAuthentication() || !auth.getAuthorities().isEmpty()
            || !Long.valueOf(41).equals(auth.getDetails()) || !Long.valueOf(41).equals(tenant.tenantId())
            || !auth.getName().equals(tenant.actor()) || tenant.gameId() != null || tenant.environmentId() != null
            || tenant.zoneId() != null || tenant.traceId() != null
            || !TransactionSynchronizationManager.isActualTransactionActive()
            || !TransactionSynchronizationManager.isCurrentTransactionReadOnly())
          throw new IllegalStateException("candidate context invariant");
        observedPrincipals.add(auth.getName());
        if (beforeAuthorization != null) beforeAuthorization.run();
      }
    };
    business = new LegacyApprovalObservationFixture(ds, mysql, tx);
    // The production schema may enforce global names. This test-only table also permits adversarial same-name tenants.
    business.jdbc.execute("DROP TABLE users");
    business.jdbc.execute("CREATE TABLE users(id BIGINT AUTO_INCREMENT PRIMARY KEY,username VARCHAR(100) NOT NULL,"
        + "tenant_id BIGINT NOT NULL,password VARCHAR(255) NOT NULL,role VARCHAR(30) NOT NULL,enabled BOOLEAN NOT NULL,"
        + "failed_login_attempts INT NOT NULL,locked_until TIMESTAMP NULL,permission_version BIGINT NOT NULL,updated_at TIMESTAMP NOT NULL)");
    // Shape-only fixtures for pre-existing route tests; formal V57 coverage is in IdentityReadContract.
    if (!mysql) {
      business.jdbc.execute("CREATE TABLE business_user_incarnation_registry(incarnation VARCHAR(36) PRIMARY KEY, tenant_id BIGINT NOT NULL)");
      business.jdbc.execute("CREATE TABLE business_user_identity(user_id BIGINT PRIMARY KEY,tenant_id BIGINT NOT NULL,incarnation VARCHAR(36) NOT NULL)");
    }
    reads = new ProbedReads(business.jdbc, mysql);
    context = new AnnotationConfigApplicationContext();
    context.register(Transactions.class);
    context.registerBean(PlatformTransactionManager.class, () -> tx);
    context.registerBean(LegacyApprovalRecipientReader.class, () -> new LegacyApprovalRecipientReader(
        business.context.getBean(LegacyApprovalObservationReader.class), reads, routes, tenants, users, authorization,
        new com.gmweb.identity.store.BusinessUserIdentityReader(em, ds)));
    context.registerBean(LegacyApprovalRecipientResolver.class,
        () -> new LegacyApprovalRecipientResolver(context.getBean(LegacyApprovalRecipientReader.class)));
    context.refresh();
    resolver = context.getBean(LegacyApprovalRecipientResolver.class);
  }

  void reset() {
    business.reset();
    beforeAuthorization = null;
    observedPrincipals.clear(); reads.details = 0;
    if (!mysql) {
      business.jdbc.update("DELETE FROM business_user_identity");
      business.jdbc.update("DELETE FROM business_user_incarnation_registry");
    }
    for (String table : List.of("member_role_assignments", "role_permissions", "tenant_members", "users",
        "permissions", "resource_scopes", "roles", "tenants")) business.jdbc.update("DELETE FROM " + table);
    business.jdbc.update("INSERT INTO tenants(id,tenant_key,name,status,timezone,locale,currency,data_region,plan_key,lifecycle_state,version,created_at) "
        + "VALUES(41,'recipients','Recipients','ACTIVE','UTC','en','USD','default','COMMUNITY','ACTIVE',0,CURRENT_TIMESTAMP)");
    new TransactionTemplate(tx).executeWithoutResult(s -> {
      requestPermission = permission("export:request"); approvePermission = permission("export:approve");
      configPermission = permission("config:read");
      ownerRole = role("owner", 41L, requestPermission, approvePermission, configPermission);
      approverRole = role("approver", 41L, approvePermission);
      operationsRole = role("operations", 41L, configPermission);
      long otherRole = role("other", 41L, requestPermission);
      var sc = new ResourceScope(); sc.setTenantId(41L); sc.setScopeType("GAME"); sc.setScopeKey("99"); em.persist(sc); scope = sc.getId();
      owner = user("owner", 41L, "NONE"); approver = user("approver", 41L, "NONE");
      operations = user("ops", 41L, "NONE"); other = user("other", 41L, "NONE"); foreign = user("owner", 42L, "NONE");
      ownerMember = member(owner); approverMember = member(approver);
      ownerAssignment = assign(ownerMember, ownerRole); assign(approverMember, approverRole);
      assign(member(operations), operationsRole); assign(member(other), otherRole);
    });
    if (!mysql) for (long id : new long[] {owner, approver, operations, other, foreign}) {
      long tenant = id == foreign ? 42 : 41;
      String token = UUID.randomUUID().toString();
      business.jdbc.update("INSERT INTO business_user_incarnation_registry(incarnation,tenant_id) VALUES(?,?)", token, tenant);
      business.jdbc.update("INSERT INTO business_user_identity(user_id,tenant_id,incarnation) VALUES(?,?,?)", id, tenant, token);
    }
    configure(owner, approver, operations, other, foreign);
  }

  long permission(String key) {
    var p = new Permission(); p.setPermissionKey(key); p.setResource("fixture"); p.setAction(key); em.persist(p); return p.getId();
  }
  long role(String key, Long tenant, long... permissions) {
    var role = new Role(); role.setRoleKey(key); role.setIdentityKey(key + "-" + tenant); role.setDisplayName(key);
    role.setTenantId(tenant); em.persist(role);
    for (long id : permissions) { var grant = new RolePermission(); grant.setRoleId(role.getId()); grant.setPermissionId(id); em.persist(grant); }
    return role.getId();
  }
  long user(String name, long tenant, String role) {
    var row = new User(); row.setUsername(name); row.setTenantId(tenant); row.setPassword("fixture"); row.setRole(role);
    em.persist(row); return row.getId();
  }
  long member(long id) { var m = new TenantMember(); m.setTenantId(41L); m.setUserId(id); em.persist(m); return m.getId(); }
  long assign(long member, long role) {
    var a = new MemberRoleAssignment(); a.setTenantMemberId(member); a.setRoleId(role); a.setScopeId(scope); em.persist(a); return a.getId();
  }
  void configure(long... users) {
    StringBuilder yaml = new StringBuilder("legacyApprovalEvents: {enabled: true, tenants: {'41': {enabled: true, revision: v")
        .append(++revision).append(", users: {");
    for (int i = 0; i < users.length; i++) {
      if (i > 0) yaml.append(", ");
      yaml.append("'").append(users[i]).append("': {targetRef: internal-").append(users[i]).append(", channel: PRIVATE_IM}");
    }
    yaml.append("}}}}");
    routes.replace(new java.io.ByteArrayInputStream(yaml.toString().getBytes(StandardCharsets.UTF_8)));
  }
  static class ProbedReads extends LegacyExportApprovalReadStore {
    int details;
    ProbedReads(org.springframework.jdbc.core.JdbcTemplate jdbc, boolean mysql) { super(jdbc, mysql); }
    @Override public java.util.Optional<ExportRow> detail(long tenant, long id) {
      details++;
      return super.detail(tenant, id);
    }
  }
  @Override public void close() { context.close(); business.close(); factory.close(); StandardServiceRegistryBuilder.destroy(registry); }
}
