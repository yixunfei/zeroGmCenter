package com.gmweb.identity.store.h2;

import static com.gmweb.identity.store.BusinessUserIdentityStore.Result.*;
import static com.gmweb.identity.store.h2.H2IdentityStoreFixture.*;
import static java.sql.Connection.*;
import static org.junit.jupiter.api.Assertions.*;

import com.gmweb.identity.store.BusinessUserIdentityStore.Result;
import com.gmweb.model.User;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.h2.engine.Constants;
import org.h2.engine.SessionLocal;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.UnexpectedRollbackException;

class H2IdentityStoreIsolationGateTest {
  private static H2IdentityStoreFixture db;

  @BeforeAll static void start() throws Exception {
    db = new H2IdentityStoreFixture(true);
    execute(db.installer, "SET QUERY_STATISTICS TRUE");
  }

  @AfterAll static void stopDatabase() throws Exception {
    if (db != null) db.close();
  }

  @Test void readCommittedFlushesAndAssignsOnOwnerConnectionThenReusesTheLease() throws Exception {
    db.seed(101);
    db.seed(102);
    try (Connection reserved = db.pool.getConnection(); Connection observer = db.runtime()) {
      SessionLocal lease = db.owner(TRANSACTION_READ_COMMITTED, status -> {
        SessionLocal physical = db.work(connection -> {
          assertEquals(TRANSACTION_READ_COMMITTED, connection.getTransactionIsolation());
          assertEquals("D05_RUNTIME", string(connection, "SELECT CURRENT_USER"));
          assertNotSame(physical(reserved), physical(connection));
          return physical(connection);
        });
        db.em.find(User.class, 101L).setFailedLoginAttempts(3);
        assertEquals(ASSIGNED, db.store.assignFirst(1, 101));
        db.work(connection -> {
          assertSame(physical, physical(connection));
          assertEquals(3, attempts(connection, 101));
          assertNotNull(incarnation(connection, 101));
          assertEquals(0, bindings(observer, 101));
          assertEquals(0, attempts(observer, 101));
          return null;
        });
        return physical;
      });
      assertEquals(1, db.pool.getHikariPoolMXBean().getActiveConnections(), "only the reserved lease remains");
      assertEquals(3, attempts(observer, 101));
      String committed = incarnation(observer, 101);
      assertNotNull(committed);
      assertTrue(committed.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"));
      db.owner(TRANSACTION_READ_COMMITTED, status -> {
        assertSame(lease, db.work(H2IdentityStoreFixture::physical));
        assertEquals(ALREADY_ASSIGNED, db.store.assignFirst(1, 101));
        assertEquals(NOT_FOUND_OR_TENANT_MISMATCH, db.store.assignFirst(2, 101));
        assertEquals(ASSIGNED, db.store.assignFirst(1, 102));
        return null;
      });
      assertTrue(committed.equals(incarnation(observer, 101)), "committed binding must stay stable");
      assertNotNull(incarnation(observer, 102));
    }
    System.out.println("D05 H2 RC: same owner session flush+insert, uncommitted invisible, committed stable, same pooled session reassigned");
  }

  @ParameterizedTest(name = "actual JDBC isolation {0} rejects before flush or assignment SQL")
  @ValueSource(ints = {TRANSACTION_READ_UNCOMMITTED, TRANSACTION_REPEATABLE_READ,
      Constants.TRANSACTION_SNAPSHOT, TRANSACTION_SERIALIZABLE})
  void rejectsNonReadCommittedAndMarksOwnerRollbackOnly(int isolation) throws Exception {
    long user = 110 + isolation;
    db.seed(user);
    int ownerIsolation = isolation == Constants.TRANSACTION_SNAPSHOT
        ? TransactionDefinition.ISOLATION_DEFAULT : isolation;
    assertThrows(UnexpectedRollbackException.class, () -> db.owner(ownerIsolation, status -> {
      db.work(connection -> {
        assertEquals(isolation, connection.getTransactionIsolation());
        assertEquals(0, bindings(connection, user));
        if (isolation == TRANSACTION_REPEATABLE_READ) {
          try (Connection writer = db.runtime()) {
            writer.setAutoCommit(false);
            assertEquals(H2IdentityStore.Result.ASSIGNED, new H2IdentityStore().assignFirst(writer, 1, user));
            writer.commit();
            assertEquals(1, bindings(writer, user));
          }
          assertEquals(0, bindings(connection, user), "the old binding snapshot must still be empty");
        }
        return null;
      });
      db.em.find(User.class, user).setFailedLoginAttempts(7);
      int before = assertDoesNotThrow(this::assignmentStatements);
      int registrations = assertDoesNotThrow(() -> scalar(db.installer, "SELECT COUNT(*) FROM " + REGISTRY));
      db.work(connection -> {
        SQLException error = assertThrows(SQLException.class, () -> new H2IdentityStore().assignFirst(connection, 1, user));
        assertEquals("45000", error.getSQLState());
        return null;
      });
      assertThrows(IllegalStateException.class, () -> db.store.assignFirst(1, user));
      assertTrue(status.isRollbackOnly(), "catching the proxy failure must not permit commit");
      assertEquals(0, db.work(connection -> attempts(connection, user)).intValue(), "dirty User must not flush");
      assertEquals(before, assertDoesNotThrow(this::assignmentStatements));
      assertEquals(registrations, assertDoesNotThrow(() -> scalar(db.installer, "SELECT COUNT(*) FROM " + REGISTRY)));
      return null;
    }));
    assertEquals(0, attempts(db.installer, user));
    assertEquals(isolation == TRANSACTION_REPEATABLE_READ ? 1 : 0, bindings(db.installer, user));
    System.out.printf("D05 H2 rejected JDBC isolation=%d: JDBC+proxy no assignment SQL, no flush, owner rollback-only%n", isolation);
  }

  @Test void readCommittedRereadsAfterPriorMissingBinding() throws Exception {
    db.seed(201);
    var writer = Executors.newSingleThreadExecutor();
    try {
      assertEquals(ALREADY_ASSIGNED, db.owner(TRANSACTION_READ_COMMITTED, status -> {
        assertEquals(0, db.work(connection -> bindings(connection, 201)).intValue());
        assertEquals(ASSIGNED, await(writer.submit(() ->
            db.owner(TRANSACTION_READ_COMMITTED, write -> db.store.assignFirst(1, 201)))));
        return db.store.assignFirst(1, 201);
      }));
      assertNotNull(incarnation(db.installer, 201));
    } finally {
      stop(writer);
    }
    System.out.println("D05 H2 RC: B read missing, A committed, B returned ALREADY_ASSIGNED");
  }

  @Test void readCommittedWaitsForUserLockThenReadsBindingAndRegistry() throws Exception {
    db.seed(202);
    var workers = Executors.newSingleThreadExecutor();
    int registryReads = registryReads();
    try {
      Future<Result> waiter = db.owner(TRANSACTION_READ_COMMITTED, status -> {
        int holder = db.work(connection -> physical(connection).getId());
        assertEquals(ASSIGNED, db.store.assignFirst(1, 202));
        var waiterId = new CompletableFuture<Integer>();
        Future<Result> outcome = workers.submit(() -> db.owner(TRANSACTION_READ_COMMITTED, waiting -> {
          db.work(connection -> {
            assertEquals(0, bindings(connection, 202), "A is holding the user lock before commit");
            waiterId.complete(physical(connection).getId());
            return null;
          });
          return db.store.assignFirst(1, 202);
        }));
        assertDoesNotThrow(() -> db.awaitBlocked(holder, await(waiterId), "SELECT ID FROM USERS", outcome));
        return outcome;
      });
      assertEquals(ALREADY_ASSIGNED, await(waiter));
      assertEquals(registryReads + 1, registryReads(), "the waiting assignment must verify the committed registration");
      assertNotNull(incarnation(db.installer, 202));
    } finally {
      stop(workers);
    }
    System.out.println("D05 H2 RC: user lock wait then ALREADY_ASSIGNED and one registry lock read");
  }

  private static int attempts(Connection connection, long user) throws SQLException {
    return scalar(connection, "SELECT failed_login_attempts FROM users WHERE id=" + user);
  }

  private int assignmentStatements() throws SQLException {
    return scalar(db.installer, """
        SELECT COALESCE(SUM(EXECUTION_COUNT), 0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
        WHERE UPPER(SQL_STATEMENT) LIKE 'SELECT ID FROM USERS%FOR UPDATE'
           OR UPPER(SQL_STATEMENT) LIKE 'SELECT INCARNATION FROM BUSINESS_USER_%FOR UPDATE'
           OR UPPER(SQL_STATEMENT) LIKE 'SELECT CASE WHEN CHAR_LENGTH(%'
           OR UPPER(SQL_STATEMENT) LIKE 'INSERT INTO BUSINESS_USER_%'
        """);
  }

  private static int registryReads() throws SQLException {
    return scalar(db.installer, """
        SELECT COALESCE(SUM(EXECUTION_COUNT), 0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
        WHERE UPPER(SQL_STATEMENT) LIKE 'SELECT INCARNATION FROM BUSINESS_USER_INCARNATION_REGISTRY%FOR UPDATE'
        """);
  }
}
