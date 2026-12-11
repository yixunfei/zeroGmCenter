package com.gmweb.identity.store.h2;

import static org.junit.jupiter.api.Assertions.*;

import com.gmweb.identity.store.BusinessUserIdentityStore.Result;
import com.gmweb.model.User;
import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Isolated feasibility counterexample, not a test of the unimplemented recipient reader. */
class IdentityReadH2SnapshotCounterexampleTest {
  private static final int WAIT = 8;

  @Test void anchorAndTenantReadsStillAllowPermissionToMixOnRepeatableRead() throws Exception {
    try (var db = new H2IdentityStoreFixture(false);
         var context = new AnnotationConfigApplicationContext()) {
      for (String table : new String[] {"roles", "role_permissions", "permissions", "tenants",
          "scheduled_jobs", "scheduled_job_runs", "export_jobs"})
        H2IdentityStoreFixture.execute(db.installer, "GRANT SELECT ON " + table + " TO " + H2IdentityStoreFixture.RUNTIME);
      H2IdentityStoreFixture.execute(db.installer, "GRANT UPDATE ON permissions TO " + H2IdentityStoreFixture.RUNTIME);
      db.seed(905);
      db.seed(906);
      context.register(H2IdentityStoreFixture.Transactions.class);
      context.registerBean(JpaTransactionManager.class, () -> {
        var tx = new JpaTransactionManager(db.em.getEntityManagerFactory());
        tx.setDataSource(db.pool);
        tx.setJpaDialect(new HibernateJpaDialect());
        return tx;
      });
      context.registerBean(ProbeReader.class, () -> new ProbeReader(db.em));
      context.refresh();
      var reader = context.getBean(ProbeReader.class);
      assertTrue(AopUtils.isAopProxy(reader));
      runPermissionAfterAnchors(db, reader, 905, false, 1);
      runPermissionAfterAnchors(db, reader, 906, true, 0);
    }
  }

  @Test void formallyMigratedH2ContrastsIdentityAndPermissionSnapshotBoundaries()
      throws Exception {
    try (var db = new H2IdentityStoreFixture(false);
         var context = new AnnotationConfigApplicationContext()) {
      for (String table : new String[] {"roles", "role_permissions", "permissions"})
        H2IdentityStoreFixture.execute(db.installer, "GRANT SELECT ON " + table + " TO " + H2IdentityStoreFixture.RUNTIME);
      H2IdentityStoreFixture.execute(db.installer, "GRANT UPDATE ON roles TO " + H2IdentityStoreFixture.RUNTIME);
      db.seed(901);
      db.seed(902);
      db.seed(903);
      db.seed(904);
      context.register(H2IdentityStoreFixture.Transactions.class);
      context.registerBean(JpaTransactionManager.class, () -> {
        var tx = new JpaTransactionManager(db.em.getEntityManagerFactory());
        tx.setDataSource(db.pool);
        tx.setJpaDialect(new HibernateJpaDialect());
        return tx;
      });
      context.registerBean(ProbeReader.class, () -> new ProbeReader(db.em));
      context.refresh();
      var reader = context.getBean(ProbeReader.class);
      assertTrue(AopUtils.isAopProxy(reader));
      runAssignmentCase(db, reader, 901, false);
      runAssignmentCase(db, reader, 902, true);
      runPermissionCase(db, reader, 903, false, 1);
      runPermissionCase(db, reader, 904, true, 0);
    }
  }

  private static void runAssignmentCase(H2IdentityStoreFixture db, ProbeReader reader, long user,
      boolean serializable) throws Exception {
    var ready = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var workers = Executors.newSingleThreadExecutor();
    try {
      Future<ReadWitness> future = workers.submit(() -> serializable
          ? reader.serializable(user, ready, release) : reader.repeatableRead(user, ready, release));
      assertTrue(ready.await(WAIT, TimeUnit.SECONDS), "reader never reached its user/permission boundary");
      int writerSession = db.owner(Connection.TRANSACTION_READ_COMMITTED, status -> {
        int session = db.work(c -> H2IdentityStoreFixture.physical(c).getId());
        assertEquals(Result.ASSIGNED, db.store.assignFirst(1, user));
        return session;
      });
      release.countDown();
      ReadWitness witness = future.get(WAIT, TimeUnit.SECONDS);
      assertTrue(witness.enabled());
      assertEquals(1, witness.permission());
      assertEquals(0, witness.binding());
      assertNotEquals(writerSession, witness.session());
      assertEquals(serializable ? Connection.TRANSACTION_SERIALIZABLE : Connection.TRANSACTION_REPEATABLE_READ,
          witness.isolation());
      try (Connection next = db.runtime()) {
        assertEquals(1, binding(next, user), "the next transaction must see the committed assignment");
      }
      System.out.printf("READ-D01 H2 formal V57 proxy=%s actual=%d sameReaderSession=true independentWriter=true "
              + "userEnabled=true permission=1 bindingAfterWriter=%d nextBinding=1%n",
          serializable ? "SERIALIZABLE" : "REPEATABLE_READ", witness.isolation(), witness.binding());
    } finally {
      release.countDown();
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(WAIT, TimeUnit.SECONDS), "reader did not terminate");
    }
  }

  private static void runPermissionCase(H2IdentityStoreFixture db, ProbeReader reader, long user,
      boolean serializable, int expectedPermission) throws Exception {
    db.owner(Connection.TRANSACTION_READ_COMMITTED, status -> {
      assertEquals(Result.ASSIGNED, db.store.assignFirst(1, user));
      return null;
    });
    H2IdentityStoreFixture.execute(db.installer, "UPDATE roles SET enabled=FALSE WHERE role_key='OPERATOR' AND tenant_id IS NULL");
    var ready = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var workers = Executors.newSingleThreadExecutor();
    try {
      Future<ReadWitness> future = workers.submit(() -> serializable
          ? reader.serializableBeforePermission(user, ready, release)
          : reader.repeatableBeforePermission(user, ready, release));
      assertTrue(ready.await(WAIT, TimeUnit.SECONDS), "reader never reached its user boundary");
      int writerSession = db.owner(Connection.TRANSACTION_READ_COMMITTED, status -> db.work(c -> {
        try (var s = c.prepareStatement("UPDATE users SET enabled=FALSE WHERE tenant_id=1 AND id=?")) {
          s.setLong(1, user); assertEquals(1, s.executeUpdate());
        }
        try (var s = c.prepareStatement("UPDATE roles SET enabled=TRUE WHERE role_key='OPERATOR' AND tenant_id IS NULL")) {
          assertEquals(1, s.executeUpdate());
        }
        return H2IdentityStoreFixture.physical(c).getId();
      }));
      release.countDown();
      ReadWitness witness = future.get(WAIT, TimeUnit.SECONDS);
      System.out.printf("READ-D01 H2 permission boundary proxy=%s actual=%d userEnabled=%s permission=%d binding=%d%n",
          serializable ? "SERIALIZABLE" : "REPEATABLE_READ", witness.isolation(), witness.enabled(),
          witness.permission(), witness.binding());
      assertTrue(witness.enabled());
      assertEquals(expectedPermission, witness.permission());
      assertEquals(1, witness.binding());
      assertNotEquals(writerSession, witness.session());
      assertEquals(serializable ? Connection.TRANSACTION_SERIALIZABLE : Connection.TRANSACTION_REPEATABLE_READ,
          witness.isolation());
      try (Connection next = db.runtime()) {
        assertEquals(0, H2IdentityStoreFixture.scalar(next, "SELECT COUNT(*) FROM users WHERE id=" + user + " AND enabled=TRUE"));
        assertEquals(1, H2IdentityStoreFixture.scalar(next,
            "SELECT COUNT(*) FROM roles WHERE role_key='OPERATOR' AND tenant_id IS NULL AND enabled=TRUE"));
      }
    } finally {
      release.countDown();
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(WAIT, TimeUnit.SECONDS), "reader did not terminate");
    }
  }

  private static void runPermissionAfterAnchors(H2IdentityStoreFixture db, ProbeReader reader, long user,
      boolean serializable, int expectedPermission) throws Exception {
    db.owner(Connection.TRANSACTION_READ_COMMITTED, status -> {
      assertEquals(Result.ASSIGNED, db.store.assignFirst(1, user));
      return null;
    });
    H2IdentityStoreFixture.execute(db.installer, "UPDATE permissions SET enabled=FALSE WHERE permission_key='config:read'");
    var ready = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var workers = Executors.newSingleThreadExecutor();
    try {
      Future<ReadWitness> future = workers.submit(() -> serializable
          ? reader.serializableAfterAnchors(user, ready, release)
          : reader.repeatableAfterAnchors(user, ready, release));
      assertTrue(ready.await(WAIT, TimeUnit.SECONDS));
      int writerSession = db.owner(Connection.TRANSACTION_READ_COMMITTED, status -> db.work(c -> {
        try (var s = c.prepareStatement("UPDATE users SET enabled=FALSE WHERE tenant_id=1 AND id=?")) {
          s.setLong(1, user); assertEquals(1, s.executeUpdate());
        }
        try (var s = c.prepareStatement("UPDATE permissions SET enabled=TRUE WHERE permission_key='config:read'")) {
          assertEquals(1, s.executeUpdate());
        }
        return H2IdentityStoreFixture.physical(c).getId();
      }));
      release.countDown();
      ReadWitness witness = future.get(WAIT, TimeUnit.SECONDS);
      System.out.printf("READ-D01 H2 anchor+tenant boundary proxy=%s actual=%d userEnabled=%s permission=%d binding=%d%n",
          serializable ? "SERIALIZABLE" : "REPEATABLE_READ", witness.isolation(), witness.enabled(),
          witness.permission(), witness.binding());
      assertTrue(witness.enabled());
      assertEquals(expectedPermission, witness.permission());
      assertEquals(1, witness.binding());
      assertNotEquals(writerSession, witness.session());
      assertEquals(serializable ? Connection.TRANSACTION_SERIALIZABLE : Connection.TRANSACTION_REPEATABLE_READ,
          witness.isolation());
      try (Connection next = db.runtime()) {
        assertEquals(0, H2IdentityStoreFixture.scalar(next, "SELECT COUNT(*) FROM users WHERE id=" + user + " AND enabled=TRUE"));
        assertEquals(1, H2IdentityStoreFixture.scalar(next,
            "SELECT COUNT(*) FROM permissions WHERE permission_key='config:read' AND enabled=TRUE"));
      }
    } finally {
      release.countDown();
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(WAIT, TimeUnit.SECONDS));
    }
  }

  private static int binding(Connection c, long user) throws Exception {
    try (PreparedStatement statement = c.prepareStatement("SELECT COUNT(*) FROM business_user_identity b "
        + "JOIN business_user_incarnation_registry r ON r.incarnation=b.incarnation AND r.tenant_id=b.tenant_id "
        + "JOIN users u ON u.id=b.user_id AND u.tenant_id=b.tenant_id WHERE u.tenant_id=? AND u.id=?")) {
      statement.setLong(1, 1);
      statement.setLong(2, user);
      try (var rows = statement.executeQuery()) { assertTrue(rows.next()); return rows.getInt(1); }
    }
  }

  record ReadWitness(boolean enabled, int permission, int binding, int session, int isolation) {}

  public static class ProbeReader {
    private final EntityManager em;
    ProbeReader(EntityManager em) { this.em = em; }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReadWitness repeatableRead(long user, CountDownLatch ready, CountDownLatch release) {
      return read(user, ready, release);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.SERIALIZABLE)
    public ReadWitness serializable(long user, CountDownLatch ready, CountDownLatch release) {
      return read(user, ready, release, false);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReadWitness repeatableBeforePermission(long user, CountDownLatch ready, CountDownLatch release) {
      return read(user, ready, release, true);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.SERIALIZABLE)
    public ReadWitness serializableBeforePermission(long user, CountDownLatch ready, CountDownLatch release) {
      return read(user, ready, release, true);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReadWitness repeatableAfterAnchors(long user, CountDownLatch ready, CountDownLatch release) {
      readAnchors();
      return read(user, ready, release, true);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.SERIALIZABLE)
    public ReadWitness serializableAfterAnchors(long user, CountDownLatch ready, CountDownLatch release) {
      readAnchors();
      return read(user, ready, release, true);
    }

    private void readAnchors() {
      em.unwrap(Session.class).doWork(c -> {
        try (var s = c.createStatement()) {
          try (var rows = s.executeQuery("SELECT r.id FROM scheduled_job_runs r LEFT JOIN scheduled_jobs j "
              + "ON j.id=r.job_id AND j.tenant_id=1 WHERE r.tenant_id=1 AND r.id=-1")) { assertFalse(rows.next()); }
          try (var rows = s.executeQuery("SELECT id FROM export_jobs WHERE tenant_id=1 AND id=-1")) { assertFalse(rows.next()); }
          try (var rows = s.executeQuery("SELECT id FROM tenants WHERE id=1")) { assertTrue(rows.next()); }
        }
      });
    }

    private ReadWitness read(long id, CountDownLatch ready, CountDownLatch release) {
      return read(id, ready, release, false);
    }

    private ReadWitness read(long id, CountDownLatch ready, CountDownLatch release, boolean gateBeforePermission) {
      assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
      assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
      assertTrue(em.isJoinedToTransaction());
      User user = em.find(User.class, id);
      assertNotNull(user);
      assertEquals(1L, user.getTenantId());
      return em.unwrap(Session.class).doReturningWork(c -> {
        int session = H2IdentityStoreFixture.physical(c).getId();
        int isolation = c.getTransactionIsolation();
        if (gateBeforePermission) awaitGate(ready, release);
        int grant;
        try (PreparedStatement s = c.prepareStatement("SELECT COUNT(*) FROM roles r "
            + "JOIN role_permissions rp ON rp.role_id=r.id JOIN permissions p ON p.id=rp.permission_id "
            + "WHERE r.role_key=? AND r.tenant_id IS NULL AND r.enabled=TRUE "
            + "AND p.permission_key='config:read' AND p.enabled=TRUE")) {
          s.setString(1, user.getRole());
          try (var rows = s.executeQuery()) { assertTrue(rows.next()); grant = rows.getInt(1); }
        }
        if (!gateBeforePermission) awaitGate(ready, release);
        try {
          int currentBinding = binding(c, id);
          assertEquals(session, H2IdentityStoreFixture.physical(c).getId());
          return new ReadWitness(user.isEnabled(), grant, currentBinding, session, isolation);
        } catch (Exception failure) {
          throw new IllegalStateException("probe failed", failure);
        }
      });
    }

    private static void awaitGate(CountDownLatch ready, CountDownLatch release) {
      ready.countDown();
      try {
        if (!release.await(WAIT, TimeUnit.SECONDS)) throw new IllegalStateException("reader release timeout");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("reader interrupted", e);
      }
    }
  }
}
