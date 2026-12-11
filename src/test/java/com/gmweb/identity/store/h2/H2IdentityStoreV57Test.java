package com.gmweb.identity.store.h2;

import static com.gmweb.identity.store.h2.H2IdentityStore.Result.ASSIGNED;
import static com.gmweb.identity.store.h2.H2IdentityStoreFixture.*;
import static java.sql.Connection.TRANSACTION_READ_COMMITTED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockStatic;

import com.gmweb.identity.store.BusinessUserIdentityStore;
import com.gmweb.model.User;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.h2.api.Trigger;
import org.h2.engine.SessionLocal;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class H2IdentityStoreV57Test {
  private static final String X = "2be0d1af-32ef-40dc-88a2-7214d9c9f912";
  private static final String Y = "2be0d1af-32ef-40dc-88a2-7214d9c9f913";
  private static final String Z = "2be0d1af-32ef-40dc-88a2-7214d9c9f914";
  private static final long POST_REGISTRATION_FAILURE = 301;
  private static final AtomicInteger AFTER_REGISTRATION = new AtomicInteger();
  private static final ThreadLocal<BindingProbe> BINDING_PROBE = new ThreadLocal<>();
  private static final ThreadLocal<CollisionBarrier> COLLISION = new ThreadLocal<>();
  private static H2IdentityStoreFixture db;

  @BeforeAll static void start() throws Exception {
    db = new H2IdentityStoreFixture(false);
    execute(db.installer, "INSERT INTO tenants(id,tenant_key,name) VALUES (2,'d05-other','Other test tenant')");
    db.seed(310);
    execute(db.installer, "CREATE TRIGGER d05_binding_probe BEFORE INSERT ON " + BINDING
        + " CALL '" + ObserveBinding.class.getName() + "'");
  }

  @AfterAll static void stopDatabase() throws Exception {
    if (db != null) db.close();
  }

  @Test void registrationThenDatabaseFailureAndSameTransactionCommitLeaveThreeTablesUnchanged() throws Exception {
    db.seed(POST_REGISTRATION_FAILURE);
    Totals before = totals(db.installer);
    execute(db.installer, "CREATE TRIGGER d05_after_binding_failure AFTER INSERT ON " + BINDING
        + " FOR EACH ROW CALL '" + FailAfterRegistration.class.getName() + "'");
    try (Connection writer = db.runtime()) {
      writer.setAutoCommit(false);
      rejected(() -> new H2IdentityStore().assignFirst(writer, 1, POST_REGISTRATION_FAILURE));
      assertEquals(1, AFTER_REGISTRATION.get(), "the database failure must follow a visible registration");
      String commit;
      try {
        writer.commit();
        commit = "success";
      } catch (SQLException failure) {
        commit = failure.getSQLState();
      }
      try (Connection observer = db.runtime()) {
        assertEquals(before, totals(observer));
        assertEquals(0, bindings(observer, POST_REGISTRATION_FAILURE));
      }
      System.out.printf("D05 H2 after registry: injected SQLSTATE=45001, commit=%s, users/bindings/registry=%s%n",
          commit, before);
      assertEquals("success", commit);
    }
  }

  @Test void realOwnerRollsBackUserBindingAndRegistryThenReusesTheSession() throws Exception {
    db.seed(302);
    Totals before = totals(db.installer);
    AtomicReference<SessionLocal> lease = new AtomicReference<>();
    try (Connection reserved = db.pool.getConnection(); Connection observer = db.runtime()) {
      assertThrows(OwnerFailure.class, () -> db.owner(TRANSACTION_READ_COMMITTED, status -> {
        lease.set(db.work(H2IdentityStoreFixture::physical));
        User user = new User();
        user.setUsername("d05-rolled-back");
        user.setPassword("test-only");
        db.em.persist(user);
        assertEquals(BusinessUserIdentityStore.Result.ASSIGNED, db.store.assignFirst(1, user.getId()));
        assertEquals(new Totals(before.users() + 1, before.bindings() + 1, before.registrations() + 1),
            db.work(H2IdentityStoreV57Test::totals));
        assertEquals(before, assertDoesNotThrow(() -> totals(observer)));
        throw new OwnerFailure();
      }));
      assertEquals(before, totals(observer));
      assertEquals(1, db.pool.getHikariPoolMXBean().getActiveConnections());
      db.owner(TRANSACTION_READ_COMMITTED, status -> {
        assertSame(lease.get(), db.work(H2IdentityStoreFixture::physical));
        assertEquals(BusinessUserIdentityStore.Result.ASSIGNED, db.store.assignFirst(1, 302));
        return null;
      });
      assertNotNull(incarnation(observer, 302));
    }
    System.out.println("D05 H2 owner failure: persisted user and assigned identity rolled back, same pooled session used again");
  }

  @ParameterizedTest(name = "rejects original {0} before the binding statement")
  @MethodSource("invalidValues")
  void rejectsInvalidWideInput(String label, String value) throws Exception {
    long user = 310;
    Totals before = totals(db.installer);
    AtomicInteger bindingStatements = new AtomicInteger();
    BINDING_PROBE.set(connection -> bindingStatements.incrementAndGet());
    try (Connection writer = db.runtime(); var generator = mockStatic(H2IncarnationGenerator.class)) {
      writer.setAutoCommit(false);
      generator.when(H2IncarnationGenerator::next).thenReturn(value);
      rejected(() -> new H2IdentityStore().assignFirst(writer, 1, user));
      generator.verify(H2IncarnationGenerator::next);
      writer.commit();
    } finally {
      BINDING_PROBE.remove();
    }
    assertEquals(0, bindingStatements.get());
    assertEquals(before, totals(db.installer));
    assertEquals(0, bindings(db.installer, user));
    System.out.printf("D05 H2 original input %s: 45000 before binding INSERT, commit unchanged%n", label);
  }

  static Stream<Arguments> invalidValues() {
    return Stream.of(
        Arguments.of("SQL NULL", null), Arguments.of("empty", ""), Arguments.of("whitespace", " \t"),
        Arguments.of("trailing space", X + " "), Arguments.of("uppercase", X.toUpperCase(Locale.ROOT)),
        Arguments.of("wrong version", X.substring(0, 14) + "5" + X.substring(15)),
        Arguments.of("wrong variant", X.substring(0, 19) + "7" + X.substring(20)),
        Arguments.of("non-ASCII", "\u00e9" + X.substring(1)),
        Arguments.of("overlong", X.repeat(100)), Arguments.of("malformed", "malformed"));
  }

  @Test void bindingCascadeKeepsHistoryAndRefusesSameAndCrossTenantReuse() throws Exception {
    long original = 321;
    long other = 322;
    db.seed(original);
    try (Connection writer = db.runtime()) {
      insertUser(writer, other, 2, "d05-other-user");
      writer.setAutoCommit(false);
      H2IdentityStore store = new H2IdentityStore();
      int baseline = totals(db.installer).registrations();
      try (var generator = mockStatic(H2IncarnationGenerator.class)) {
        generator.when(H2IncarnationGenerator::next).thenReturn(X);
        assertEquals(ASSIGNED, store.assignFirst(writer, 1, original));
        writer.commit();
        assertTrue(X.equals(incarnation(db.installer, original)));
        execute(db.installer, "DELETE FROM users WHERE id=" + original);
        assertEquals(0, bindings(db.installer, original));
        assertEquals(baseline + 1, totals(db.installer).registrations());
        assertEquals(1, scalar(db.installer, "SELECT COUNT(*) FROM " + REGISTRY + " WHERE incarnation='" + X + "' AND tenant_id=1"));
        insertUser(writer, original, 1, "d05-rebuilt");
        writer.commit();
        rejected(() -> store.assignFirst(writer, 1, original));
        rejected(() -> store.assignFirst(writer, 2, other));
        writer.commit();
        assertEquals(0, bindings(db.installer, original));
        assertEquals(0, bindings(db.installer, other));
        assertEquals(baseline + 1, totals(db.installer).registrations());
        generator.when(H2IncarnationGenerator::next).thenReturn(Y);
        assertEquals(ASSIGNED, store.assignFirst(writer, 1, original));
        writer.commit();
        assertTrue(Y.equals(incarnation(db.installer, original)));
        assertEquals(baseline + 2, totals(db.installer).registrations());
      }
    }
    System.out.println("D05 H2 history: deletion cascaded binding, registry retained, same/cross-tenant collision rejected, new v4 committed");
  }

  @Test void concurrentSameValueReachesRegistryOnBothConnectionsAndOnlyOneCommits() throws Exception {
    db.seed(331);
    db.seed(332);
    Totals before = totals(db.installer);
    execute(db.installer, "CREATE TRIGGER d05_registry_collision BEFORE INSERT ON " + REGISTRY
        + " FOR EACH ROW CALL '" + ObserveCollision.class.getName() + "'");
    var worker = Executors.newSingleThreadExecutor();
    var barrier = new CollisionBarrier(new CompletableFuture<>(), new CompletableFuture<>());
    try (Connection winner = db.runtime(); var generator = mockStatic(H2IncarnationGenerator.class)) {
      winner.setAutoCommit(false);
      generator.when(H2IncarnationGenerator::next).thenReturn(Z);
      assertEquals(ASSIGNED, new H2IdentityStore().assignFirst(winner, 1, 331));
      var loser = worker.submit(() -> {
        COLLISION.set(barrier);
        try (Connection connection = db.runtime(); var competingGenerator = mockStatic(H2IncarnationGenerator.class)) {
          connection.setAutoCommit(false);
          competingGenerator.when(H2IncarnationGenerator::next).thenReturn(Z);
          rejected(() -> new H2IdentityStore().assignFirst(connection, 1, 332));
          connection.commit();
        } finally {
          COLLISION.remove();
        }
        return true;
      });
      assertNotSame(physical(winner), await(barrier.atRegistry()));
      assertEquals(before, totals(db.installer), "winner is uncommitted when loser reaches the same key");
      winner.commit();
      barrier.winnerCommitted().complete(null);
      assertTrue(await(loser));
    } finally {
      barrier.winnerCommitted().complete(null);
      stop(worker);
    }
    assertEquals(new Totals(before.users(), before.bindings() + 1, before.registrations() + 1), totals(db.installer));
    assertTrue(Z.equals(incarnation(db.installer, 331)));
    assertEquals(0, bindings(db.installer, 332));
    System.out.println("D05 H2 same value: independent contender reached registry before winner commit; loser 45000 and commit without residual");
  }

  @Test void liveScopeRejectsNestedAssignmentWrongSessionAndWrongThread() throws Exception {
    db.seed(341);
    db.seed(342);
    db.seed(343);
    var worker = Executors.newSingleThreadExecutor();
    try (Connection owner = db.runtime(); Connection other = db.runtime()) {
      owner.setAutoCommit(false);
      other.setAutoCommit(false);
      H2IdentityStore store = new H2IdentityStore();
      assertEquals(ASSIGNED, store.assignFirst(owner, 1, 341));
      owner.commit();
      SessionLocal ownerSession = physical(owner);
      assertNotSame(ownerSession, physical(other));
      AtomicInteger checks = new AtomicInteger();
      BINDING_PROBE.set(connection -> {
        if (physical(connection) != ownerSession) return;
        H2IdentityScope.bindingStatement(connection);
        // A nested read of an already bound user cannot return ALREADY_ASSIGNED during the open scope.
        rejected(() -> store.assignFirst(connection, 1, 341));
        rejected(() -> execute(other, "INSERT INTO " + BINDING + " VALUES (343,1,'" + X + "')"));
        // Calling the real guard with the same session on a worker isolates the thread check
        // without asking H2 to run concurrent SQL on a session held by the current trigger.
        assertEquals("45000", await(worker.submit(() ->
            assertThrows(SQLException.class, () -> H2IdentityScope.bindingStatement(connection)).getSQLState())));
        checks.incrementAndGet();
      });
      try {
        assertEquals(ASSIGNED, store.assignFirst(owner, 1, 342));
        owner.commit();
        other.commit();
      } finally {
        BINDING_PROBE.remove();
      }
      assertEquals(1, checks.get());
      assertNotNull(incarnation(db.installer, 342));
      assertEquals(0, bindings(db.installer, 343));
    } finally {
      stop(worker);
    }
    System.out.println("D05 H2 open scope: same session guard passed, nested assignment, second session SQL and other thread guard rejected");
  }

  private static void rejected(org.junit.jupiter.api.function.Executable call) {
    assertEquals("45000", assertThrows(SQLException.class, call).getSQLState());
  }

  private static Totals totals(Connection connection) throws SQLException {
    return new Totals(scalar(connection, "SELECT COUNT(*) FROM users"),
        scalar(connection, "SELECT COUNT(*) FROM " + BINDING), scalar(connection, "SELECT COUNT(*) FROM " + REGISTRY));
  }

  private record Totals(int users, int bindings, int registrations) {}
  private record CollisionBarrier(CompletableFuture<SessionLocal> atRegistry, CompletableFuture<Void> winnerCommitted) {}

  @FunctionalInterface
  private interface BindingProbe {
    void observe(Connection connection) throws SQLException;
  }

  public static final class ObserveBinding implements Trigger {
    @Override public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
      BindingProbe probe = BINDING_PROBE.get();
      if (probe != null) probe.observe(connection);
    }
  }

  public static final class FailAfterRegistration implements Trigger {
    @Override public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
      if (((Number) newRow[0]).longValue() != POST_REGISTRATION_FAILURE) return;
      try (var statement = connection.prepareStatement(
          "SELECT COUNT(*) FROM " + REGISTRY + " WHERE incarnation=? AND tenant_id=?")) {
        statement.setString(1, (String) newRow[2]);
        statement.setLong(2, ((Number) newRow[1]).longValue());
        try (var rows = statement.executeQuery()) {
          if (!rows.next() || rows.getInt(1) != 1) throw new SQLException("Test registration missing", "45002");
        }
      }
      AFTER_REGISTRATION.incrementAndGet();
      throw new SQLException("Test failure after registration", "45001");
    }
  }

  public static final class ObserveCollision implements Trigger {
    @Override public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
      CollisionBarrier barrier = COLLISION.get();
      if (barrier == null) return;
      assertTrue(Z.equals(newRow[0]), "contender must attempt the same registry key");
      barrier.atRegistry().complete(physical(connection));
      await(barrier.winnerCommitted());
    }
  }

  private static final class OwnerFailure extends RuntimeException {}
}
