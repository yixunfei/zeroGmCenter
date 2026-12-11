package com.gmweb.identity.store.h2;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.h2.engine.SessionLocal;
import org.h2.jdbc.JdbcConnection;

/** Private, single-statement permission; it is never exposed as an SQL function. */
final class H2IdentityScope {
  private enum Stage { ASSIGNING, IN_BINDING_GUARD, INSERTING_REGISTRY, REGISTERED, CONSUMED }
  private static final ThreadLocal<H2IdentityScope> CURRENT = new ThreadLocal<>();

  private final Thread thread = Thread.currentThread();
  private final SessionLocal session;
  private final long tenantId;
  private final long userId;
  private final String incarnation;
  private Stage stage = Stage.ASSIGNING;

  private H2IdentityScope(SessionLocal session, long tenantId, long userId, String incarnation) {
    this.session = session;
    this.tenantId = tenantId;
    this.userId = userId;
    this.incarnation = incarnation;
  }

  static int insert(Connection connection, long tenantId, long userId, String incarnation)
      throws SQLException {
    requireOutsideScope();
    if (connection.getAutoCommit()) throw denied();
    H2IdentityScope scope = new H2IdentityScope(session(connection), tenantId, userId, incarnation);
    CURRENT.set(scope);
    try (PreparedStatement statement = connection.prepareStatement(
        "INSERT INTO business_user_identity(user_id, tenant_id, incarnation) VALUES (?, ?, ?)")) {
      statement.setLong(1, userId);
      statement.setLong(2, tenantId);
      statement.setString(3, incarnation);
      int rows = statement.executeUpdate();
      if (rows != 1 || scope.stage != Stage.CONSUMED) throw denied();
      return rows;
    } finally {
      try {
        CURRENT.remove();
        if (CURRENT.get() != null) throw denied();
      } catch (Throwable failure) {
        // H2's JDBC abort is a no-op. Invalidate the actual session before the lease returns.
        try { scope.session.close(); } catch (Throwable ignored) { /* fail closed */ }
        throw denied();
      }
    }
  }

  static void bindingStatement(Connection connection) throws SQLException {
    require(connection, Stage.ASSIGNING);
  }

  static void registryStatement(Connection connection) throws SQLException {
    require(connection, Stage.INSERTING_REGISTRY);
  }

  static void bindingRow(Connection connection, Object[] row) throws SQLException {
    H2IdentityScope scope = require(connection, Stage.ASSIGNING);
    if (row == null || row.length != 3 || !number(row[0], scope.userId)
        || !number(row[1], scope.tenantId) || !scope.incarnation.equals(row[2])) throw denied();
    scope.stage = Stage.IN_BINDING_GUARD;
    scope.stage = Stage.INSERTING_REGISTRY;
    try (PreparedStatement statement = connection.prepareStatement(
        "INSERT INTO business_user_incarnation_registry(incarnation, tenant_id) VALUES (?, ?)")) {
      statement.setString(1, scope.incarnation);
      statement.setLong(2, scope.tenantId);
      if (statement.executeUpdate() != 1 || scope.stage != Stage.REGISTERED) throw denied();
    }
    scope.stage = Stage.CONSUMED;
  }

  static void registryRow(Connection connection, Object[] row) throws SQLException {
    H2IdentityScope scope = require(connection, Stage.INSERTING_REGISTRY);
    if (row == null || row.length != 2 || !scope.incarnation.equals(row[0])
        || !number(row[1], scope.tenantId)) throw denied();
    scope.stage = Stage.REGISTERED;
  }

  private static H2IdentityScope require(Connection connection, Stage expected) throws SQLException {
    H2IdentityScope scope = CURRENT.get();
    if (scope == null || scope.thread != Thread.currentThread() || scope.stage != expected
        || scope.session != session(connection)) throw denied();
    return scope;
  }

  static void requireEmbedded(Connection connection) throws SQLException {
    session(connection);
  }

  static void requireOutsideScope() throws SQLException {
    if (CURRENT.get() != null) throw denied();
  }

  private static SessionLocal session(Connection connection) throws SQLException {
    // Only the embedded driver and the application's known pool wrapper are accepted.
    if (!(connection instanceof JdbcConnection)
        && !(connection instanceof com.zaxxer.hikari.pool.ProxyConnection)) throw denied();
    JdbcConnection jdbc = connection.unwrap(JdbcConnection.class);
    if (!(jdbc.getSession() instanceof SessionLocal local)) throw denied();
    return local;
  }

  private static boolean number(Object value, long expected) {
    return value instanceof Number number && number.longValue() == expected;
  }

  static SQLException denied() { return new SQLException("Identity storage guard rejected operation", "45000"); }
}
