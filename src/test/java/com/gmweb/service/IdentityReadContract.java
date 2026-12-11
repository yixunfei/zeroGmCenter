package com.gmweb.service;

import static com.gmweb.service.LegacyApprovalRecipients.Status.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.Serializable;
import java.lang.reflect.Modifier;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.aop.support.AopUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** One bounded set of identical contract checks against each formally migrated dialect. */
final class IdentityReadContract {
  private static final int WAIT = 10;
  private static final String CORRUPT = "f1111111-1111-4111-8111-111111111111";

  static void exercise(boolean mysql) throws Exception {
    try (var f = new IdentityReadFixture(mysql)) {
      assertTrue(AopUtils.isAopProxy(f.resolver));
      assertTrue(AopUtils.isAopProxy(f.context.getBean(LegacyApprovalRecipientReader.class)));
      f.seed(901, 1); f.seed(902, 1); f.seed(903, 2); f.assign(1, 901);
      f.configure(901, 902);
      int before = f.identityReads.get();
      var legacy = f.resolver.resolve(f.observation);
      assertEquals(ELIGIBLE, legacy.status());
      assertEquals(2, legacy.references().size());
      assertEquals(before, f.identityReads.get(), "legacy resolve must not gate old NULL users");
      var missing = f.prepare();
      assertClosed(missing);
      assertEquals(2, f.identityReads.get() - before, "A was read before B failed");
      f.assign(1, 902);
      var eligible = f.prepare();
      assertEquals(ELIGIBLE, eligible.status());
      assertEquals(2, eligible.recipients().references().size());
      var authorized = eligible.authorizedReferences();
      assertEquals(2, authorized.size());
      for (int i = 0; i < 2; i++) {
        var value = authorized.get(i);
        assertSame(eligible.recipients().references().get(i), value.reference());
        assertEquals(1, value.tenantId());
        assertEquals(value.reference().userId(), value.userId());
        assertTrue(value.businessIncarnation().matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"));
        assertEquals("AuthorizedReference", value.toString());
        assertFalse(eligible.toString().contains(value.businessIncarnation()));
      }
      assertFalse(Serializable.class.isAssignableFrom(authorized.get(0).getClass()));
      assertTrue(Modifier.isFinal(authorized.get(0).getClass().getModifiers()));
      assertTrue(java.util.Arrays.stream(authorized.get(0).getClass().getDeclaredConstructors())
          .allMatch(c -> Modifier.isPrivate(c.getModifiers())));
      assertThrows(UnsupportedOperationException.class, authorized::clear);
      assertThrows(UnsupportedOperationException.class, () -> eligible.recipients().references().clear());
      rejectSplicedReferences(eligible);
      List<String> tokens = authorized.stream().map(LegacyApprovalRecipientReader.AuthorizedReference::businessIncarnation).toList();
      var repeated = f.prepare();
      assertEquals(tokens, repeated.authorizedReferences().stream()
          .map(LegacyApprovalRecipientReader.AuthorizedReference::businessIncarnation).toList());
      assertEquals(f.anchorSession.get(), f.authSession.get());
      assertEquals(f.authSession.get(), f.identitySession.get());
      assertEquals(mysql ? Connection.TRANSACTION_REPEATABLE_READ : Connection.TRANSACTION_SERIALIZABLE, f.isolation.get());
      assertTrue(f.source.writes.isEmpty(), "prepareRoute must issue no identity or other writes");
      assertTrue(f.source.locks.isEmpty(), "prepareRoute must use ordinary consistent reads");
      shortCircuitsAndFaults(f);
      concurrentDisable(f);
      concurrentFirstAssignment(f);
      completionFailure(f);
      outerTransaction(f);
      corruptInstalledFixtures(f);
      assertTrue(f.source.writes.isEmpty(), "all tracked preparations are read-only");
      assertTrue(f.source.locks.isEmpty(), "all tracked preparations are non-locking");
      System.out.println("READ-D01 " + (mysql ? "MySQL" : "H2")
          + " contract: two bindings, null/invalid/registry faults, short circuits, connection, read-only, concurrency, completion failure");
    }
  }

  private static void rejectSplicedReferences(LegacyApprovalRecipientReader.RoutePreparation value) throws Exception {
    var old = value.recipients();
    var original = old.references().get(0);
    var duplicateShape = new LegacyApprovalRecipients.Reference(original.tenantId(), original.userId(),
        original.binding(), original.groups(), original.entry());
    var references = new java.util.ArrayList<>(old.references());
    references.set(0, duplicateShape);
    var spliced = new LegacyApprovalRecipients(old.status(), old.observation(), old.revision(), old.contentVersion(),
        old.globalEnabled(), old.tenantEnabled(), references);
    var captured = LegacyApprovalRecipientReader.RoutePreparation.class.getDeclaredMethod("captured",
        UnauthorisedApprovalRoute.Snapshot.class, LegacyApprovalRecipients.class, List.class);
    captured.setAccessible(true); // Exercise rejection even with privileged test reflection.
    assertClosed((LegacyApprovalRecipientReader.RoutePreparation) captured.invoke(null, value.routeSnapshot(), spliced,
        value.authorizedReferences()));
    assertClosed((LegacyApprovalRecipientReader.RoutePreparation) captured.invoke(null, value.routeSnapshot(), old, List.of()));
  }

  private static void shortCircuitsAndFaults(IdentityReadFixture f) throws Exception {
    int before = f.identityReads.get();
    f.configure(903);
    assertEquals(NO_RECIPIENT, f.prepare().status());
    assertEquals(before, f.identityReads.get(), "a foreign user must not trigger an identity lookup");
    f.disableRoute();
    assertEquals(DISABLED, f.prepare().status());
    assertEquals(before, f.identityReads.get());
    f.configure(901);
    f.execute("UPDATE permissions SET enabled=FALSE WHERE permission_key='config:read'");
    assertEquals(NO_RECIPIENT, f.prepare().status());
    assertEquals(before, f.identityReads.get(), "a successfully denied permission does not read identity");
    f.execute("UPDATE permissions SET enabled=TRUE WHERE permission_key='config:read'");
    f.failAuthorization = true;
    assertClosed(f.prepare());
    f.failAuthorization = false;
    f.failIdentity = true;
    assertClosed(f.prepare());
    f.failIdentity = false;
    try {
      f.revokeSelect("permissions");
      assertClosed(f.prepare());
    } finally { f.grantSelect("permissions"); }
    try {
      f.revokeSelect("business_user_incarnation_registry");
      assertClosed(f.prepare());
    } finally { f.grantSelect("business_user_incarnation_registry"); }
  }

  private static void concurrentDisable(IdentityReadFixture f) throws Exception {
    f.configure(901);
    var ready = new CountDownLatch(1); var release = new CountDownLatch(1);
    var once = new AtomicBoolean(); var worker = Executors.newSingleThreadExecutor();
    f.afterAuthorization = () -> gate(once, ready, release);
    try {
      Future<LegacyApprovalRecipientReader.RoutePreparation> first = worker.submit(f::prepare);
      assertTrue(ready.await(WAIT, TimeUnit.SECONDS));
      f.execute("UPDATE users SET enabled=FALSE WHERE id=901 AND tenant_id=1");
      release.countDown();
      assertEquals(ELIGIBLE, first.get(WAIT, TimeUnit.SECONDS).status());
      f.afterAuthorization = null;
      assertEquals(NO_RECIPIENT, f.prepare().status());
    } finally {
      f.afterAuthorization = null; release.countDown(); worker.shutdownNow();
      assertTrue(worker.awaitTermination(WAIT, TimeUnit.SECONDS));
      f.execute("UPDATE users SET enabled=TRUE WHERE id=901 AND tenant_id=1");
    }
  }

  private static void concurrentFirstAssignment(IdentityReadFixture f) throws Exception {
    f.seed(904, 1); f.configure(904);
    var ready = new CountDownLatch(1); var release = new CountDownLatch(1);
    var once = new AtomicBoolean(); var worker = Executors.newSingleThreadExecutor();
    f.afterAuthorization = () -> gate(once, ready, release);
    try {
      Future<LegacyApprovalRecipientReader.RoutePreparation> first = worker.submit(f::prepare);
      assertTrue(ready.await(WAIT, TimeUnit.SECONDS));
      f.assign(1, 904);
      release.countDown();
      assertClosed(first.get(WAIT, TimeUnit.SECONDS));
      f.afterAuthorization = null;
      assertEquals(ELIGIBLE, f.prepare().status());
    } finally {
      f.afterAuthorization = null; release.countDown(); worker.shutdownNow();
      assertTrue(worker.awaitTermination(WAIT, TimeUnit.SECONDS));
    }
  }

  private static void gate(AtomicBoolean once, CountDownLatch ready, CountDownLatch release) {
    if (!once.compareAndSet(false, true)) return;
    ready.countDown();
    try { if (!release.await(WAIT, TimeUnit.SECONDS)) throw new IllegalStateException("test gate timeout"); }
    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("test interrupted"); }
  }

  private static void completionFailure(IdentityReadFixture f) {
    f.configure(901);
    var once = new AtomicBoolean();
    f.afterAuthorization = () -> {
      if (once.compareAndSet(false, true)) TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override public void beforeCommit(boolean readOnly) { throw new IllegalStateException("private commit detail"); }
      });
    };
    try { assertClosed(f.prepare()); }
    finally { f.afterAuthorization = null; }
  }

  private static void outerTransaction(IdentityReadFixture f) {
    f.configure(901);
    var outer = new TransactionTemplate(f.tx);
    outer.setIsolationLevel(Connection.TRANSACTION_READ_COMMITTED);
    outer.executeWithoutResult(status -> {
      int before = f.session();
      assertEquals(ELIGIBLE, f.prepare().status());
      assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
      assertEquals(before, f.session());
    });
  }

  private static void corruptInstalledFixtures(IdentityReadFixture f) throws Exception {
    f.configure(901, 902);
    if (f.mysql) {
      f.execute("REVOKE EXECUTE ON PROCEDURE " + f.schema + ".gm_identity_assign_first FROM '" + f.runtime + "'@'%'");
      f.execute("ALTER TABLE users DROP FOREIGN KEY fk_identity_user_registry");
      f.execute("ALTER TABLE users DROP CHECK ck_identity_user_v4");
      f.execute("ALTER TABLE business_user_incarnation_registry DROP CHECK ck_identity_registry_v4");
      f.execute("DROP TRIGGER gm_identity_users_update");
    } else {
      f.execute("REVOKE INSERT ON business_user_identity FROM " + f.runtime);
      f.execute("REVOKE INSERT ON business_user_incarnation_registry FROM " + f.runtime);
      f.execute("ALTER TABLE business_user_identity DROP CONSTRAINT fk_identity_binding_registry");
      f.execute("ALTER TABLE business_user_identity DROP CONSTRAINT ck_identity_binding_v4");
      f.execute("ALTER TABLE business_user_incarnation_registry DROP CONSTRAINT ck_identity_registry_v4");
      f.execute("DROP TRIGGER gm_identity_registry_stmt");
      f.execute("DROP TRIGGER gm_identity_registry_row");
    }
    try (Connection runtime = f.pool.getConnection(); var sql = runtime.createStatement()) {
      SQLException denied = assertThrows(SQLException.class, () -> sql.executeUpdate(f.mysql
          ? "UPDATE users SET business_incarnation=business_incarnation WHERE id=902"
          : "INSERT INTO business_user_identity(user_id,tenant_id,incarnation) SELECT 902,1,'" + CORRUPT + "' WHERE FALSE"));
      if (f.mysql) assertTrue(denied.getErrorCode() == 1142 || denied.getErrorCode() == 1143);
      else assertEquals(90096, denied.getErrorCode());
    }
    setIdentity(f, CORRUPT);
    assertClosed(f.prepare());
    f.execute("INSERT INTO business_user_incarnation_registry(incarnation,tenant_id) VALUES('" + CORRUPT + "',2)");
    assertClosed(f.prepare());
    String malformed = CORRUPT.toUpperCase(java.util.Locale.ROOT);
    f.execute("INSERT INTO business_user_incarnation_registry(incarnation,tenant_id) VALUES('" + malformed + "',1)");
    setIdentity(f, malformed);
    assertClosed(f.prepare());
  }

  private static void setIdentity(IdentityReadFixture f, String value) throws SQLException {
    f.execute(f.mysql ? "UPDATE users SET business_incarnation='" + value + "' WHERE id=902"
        : "UPDATE business_user_identity SET incarnation='" + value + "' WHERE user_id=902");
  }

  private static void assertClosed(LegacyApprovalRecipientReader.RoutePreparation value) {
    assertEquals(PREPARE_FAILED, value.status());
    assertTrue(value.recipients().references().isEmpty());
    assertTrue(value.authorizedReferences().isEmpty());
    assertFalse(value.toString().contains("sensitive"));
    assertFalse(value.recipients().toString().contains(CORRUPT));
  }
}
