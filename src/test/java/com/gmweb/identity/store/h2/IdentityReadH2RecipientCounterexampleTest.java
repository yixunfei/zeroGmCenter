package com.gmweb.identity.store.h2;

import static org.junit.jupiter.api.Assertions.*;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.*;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Real recipient proxy regression for the previously witnessed H2 RR counterexample. */
class IdentityReadH2RecipientCounterexampleTest {
  private static final int WAIT = 8;

  @Test void recipientProxyKeepsUserAndPermissionInTheSameH2Snapshot() throws Exception {
    try (var db = new H2IdentityStoreFixture(false);
         var context = new AnnotationConfigApplicationContext()) {
      for (String table : List.of("tenants", "scheduled_jobs", "scheduled_job_runs", "export_jobs",
          "tenant_members", "member_role_assignments", "roles", "role_permissions", "permissions", "resource_scopes"))
        H2IdentityStoreFixture.execute(db.installer, "GRANT SELECT ON " + table + " TO " + H2IdentityStoreFixture.RUNTIME);
      H2IdentityStoreFixture.execute(db.installer, "GRANT UPDATE ON permissions TO " + H2IdentityStoreFixture.RUNTIME);
      db.seed(907);
      db.owner(Connection.TRANSACTION_READ_COMMITTED, status -> {
        assertEquals(com.gmweb.identity.store.BusinessUserIdentityStore.Result.ASSIGNED, db.store.assignFirst(1, 907));
        return null;
      });
      H2IdentityStoreFixture.execute(db.installer, "UPDATE permissions SET enabled=FALSE WHERE permission_key='config:read'");
      H2IdentityStoreFixture.execute(db.installer, "INSERT INTO scheduled_jobs"
          + "(id,tenant_id,job_key,name,task_type,target_ref,cron_expression) "
          + "VALUES(910,1,'identity-read-d01','test','EXPORT','internal','0 * * * * *')");
      H2IdentityStoreFixture.execute(db.installer, "INSERT INTO scheduled_job_runs"
          + "(id,tenant_id,job_id,status,idempotency_key) VALUES(911,1,910,'UNKNOWN','identity-read-d01')");

      context.register(H2IdentityStoreFixture.Transactions.class);
      context.registerBean(LocalContainerEntityManagerFactoryBean.class, () -> factory(db));
      context.registerBean(JpaTransactionManager.class, () -> {
        var tx = new JpaTransactionManager(context.getBean(EntityManagerFactory.class));
        tx.setDataSource(db.pool);
        tx.setJpaDialect(new HibernateJpaDialect());
        return tx;
      });
      context.registerBean(EntityManager.class, () ->
          SharedEntityManagerCreator.createSharedEntityManager(context.getBean(EntityManagerFactory.class)));
      context.refresh();
      EntityManager em = context.getBean(EntityManager.class);
      var repositories = new JpaRepositoryFactory(em);
      var users = repositories.getRepository(UserRepository.class);
      var tenants = repositories.getRepository(TenantRepository.class);
      var ready = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var userSession = new AtomicInteger();
      var isolation = new AtomicInteger();
      var authorization = new AuthorizationService(users, repositories.getRepository(TenantMemberRepository.class),
          repositories.getRepository(MemberRoleAssignmentRepository.class), repositories.getRepository(RoleRepository.class),
          repositories.getRepository(RolePermissionRepository.class), repositories.getRepository(PermissionRepository.class),
          repositories.getRepository(ResourceScopeRepository.class)) {
        @Override public boolean hasForRecipient(Authentication auth, String permission, long tenantId, long userId) {
          assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
          assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
          em.unwrap(Session.class).doWork(c -> {
            userSession.set(H2IdentityStoreFixture.physical(c).getId());
            isolation.set(c.getTransactionIsolation());
          });
          ready.countDown();
          try {
            if (!release.await(WAIT, TimeUnit.SECONDS)) throw new IllegalStateException("permission gate timeout");
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("permission gate interrupted", e);
          }
          return super.hasForRecipient(auth, permission, tenantId, userId);
        }
      };
      var jdbc = new JdbcTemplate(db.pool);
      var anchorSession = new AtomicInteger();
      var parents = new LegacyApprovalObservationStore(jdbc) {
        @Override public java.util.Optional<Parent> parent(long tenant, long run) {
          anchorSession.set(jdbc.queryForObject("CALL SESSION_ID()", Integer.class));
          return super.parent(tenant, run);
        }
      };
      var reads = new LegacyExportApprovalReadStore(jdbc, context.getBean(EntityManagerFactory.class));
      var routes = new TenantApprovalRouteRegistry("");
      routes.replace(new ByteArrayInputStream(("legacyApprovalEvents: {enabled: true, tenants: {'1': "
          + "{enabled: true, revision: v1, users: {'907': {targetRef: internal-907, channel: PRIVATE_IM}}}}}")
          .getBytes(StandardCharsets.UTF_8)));
      context.registerBean(LegacyApprovalObservationReader.class, () -> new LegacyApprovalObservationReader(reads, parents));
      context.registerBean(LegacyApprovalEventObserver.class,
          () -> new LegacyApprovalEventObserver(context.getBean(LegacyApprovalObservationReader.class)));
      context.registerBean(LegacyApprovalRecipientReader.class, () -> new LegacyApprovalRecipientReader(
          context.getBean(LegacyApprovalObservationReader.class), reads, routes, tenants, users, authorization,
          new com.gmweb.identity.store.BusinessUserIdentityReader(em, db.pool)));
      context.registerBean(LegacyApprovalRecipientResolver.class,
          () -> new LegacyApprovalRecipientResolver(context.getBean(LegacyApprovalRecipientReader.class)));
      var resolver = context.getBean(LegacyApprovalRecipientResolver.class);
      assertTrue(AopUtils.isAopProxy(resolver));
      assertTrue(AopUtils.isAopProxy(context.getBean(LegacyApprovalRecipientReader.class)));
      var hint = new LegacyApprovalHint(1, LegacyApprovalHint.Kind.PARENT_UNKNOWN, null, 911L, 910L,
          null, LegacyApprovalHint.Change.UPDATED_ONE, LegacyApprovalHint.Outcome.UNKNOWN);
      var observation = context.getBean(LegacyApprovalEventObserver.class).observe(hint);
      assertNotNull(observation.observation());
      var workers = Executors.newSingleThreadExecutor();
      try {
        Future<LegacyApprovalRecipientReader.RoutePreparation> future = workers.submit(() -> resolver.prepareRoute(observation));
        assertTrue(ready.await(WAIT, TimeUnit.SECONDS), "recipient did not reach authorization");
        int writerSession = db.owner(Connection.TRANSACTION_READ_COMMITTED, status -> db.work(c -> {
          try (var s = c.createStatement()) {
            assertEquals(1, s.executeUpdate("UPDATE users SET enabled=FALSE WHERE id=907 AND tenant_id=1"));
            assertEquals(1, s.executeUpdate("UPDATE permissions SET enabled=TRUE WHERE permission_key='config:read'"));
          }
          return H2IdentityStoreFixture.physical(c).getId();
        }));
        release.countDown();
        var result = future.get(WAIT, TimeUnit.SECONDS);
        assertEquals(LegacyApprovalRecipients.Status.NO_RECIPIENT, result.status());
        assertTrue(result.recipients().references().isEmpty());
        int firstAnchorSession = anchorSession.get();
        assertEquals(LegacyApprovalRecipients.Status.NO_RECIPIENT, resolver.prepareRoute(observation).status());
        assertEquals(Connection.TRANSACTION_SERIALIZABLE, isolation.get());
        assertEquals(firstAnchorSession, userSession.get());
        assertNotEquals(writerSession, userSession.get());
        System.out.println("READ-D01 real H2 recipient proxy: old disabled permission => NO_RECIPIENT; next disabled user => NO_RECIPIENT; actual SERIALIZABLE; anchor/auth same session");
      } finally {
        release.countDown();
        workers.shutdownNow();
        assertTrue(workers.awaitTermination(WAIT, TimeUnit.SECONDS));
      }
    }
  }

  private static LocalContainerEntityManagerFactoryBean factory(H2IdentityStoreFixture db) {
    var factory = new LocalContainerEntityManagerFactoryBean();
    factory.setDataSource(db.pool);
    factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
    factory.setManagedTypes(PersistenceManagedTypes.of(User.class.getName(), Tenant.class.getName(),
        TenantMember.class.getName(), MemberRoleAssignment.class.getName(), Role.class.getName(),
        RolePermission.class.getName(), Permission.class.getName(), ResourceScope.class.getName()));
    factory.getJpaPropertyMap().put("hibernate.physical_naming_strategy",
        "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy");
    return factory;
  }
}
