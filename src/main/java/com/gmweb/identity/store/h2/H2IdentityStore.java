package com.gmweb.identity.store.h2;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** JDBC portion of the internal transaction adapter. The caller owns and retains the transaction. */
public final class H2IdentityStore {
  public enum Result { ASSIGNED, ALREADY_ASSIGNED, NOT_FOUND_OR_TENANT_MISMATCH }
  private static final String PATTERN = "^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$";

  public Result assignFirst(Connection connection, long tenantId, long userId) throws SQLException {
    try {
      if (tenantId <= 0 || userId <= 0) throw H2IdentityScope.denied();
      requireAssignmentTransaction(connection);
      if (!lockUser(connection, tenantId, userId)) return Result.NOT_FOUND_OR_TENANT_MISMATCH;
      String existing = readBinding(connection, tenantId, userId);
      if (existing != null) {
        if (!valid(connection, existing) || !registered(connection, tenantId, existing)) {
          throw H2IdentityScope.denied();
        }
        return Result.ALREADY_ASSIGNED;
      }
      String value = H2IncarnationGenerator.next();
      if (!valid(connection, value)) throw H2IdentityScope.denied();
      H2IdentityScope.insert(connection, tenantId, userId, value);
      return Result.ASSIGNED;
    } catch (SQLException | RuntimeException failure) {
      // Do not expose generated values or driver SQL in exceptions and logs.
      throw new SQLException("Identity storage operation failed", "45000");
    }
  }

  static void requireAssignmentTransaction(Connection connection) throws SQLException {
    H2IdentityScope.requireOutsideScope();
    H2IdentityScope.requireEmbedded(connection);
    // The owner selects READ COMMITTED at transaction start. This checks the current JDBC value.
    if (connection.getAutoCommit() || connection.isReadOnly()
        || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
      throw H2IdentityScope.denied();
    }
  }

  private static boolean lockUser(Connection connection, long tenantId, long userId) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(
        "SELECT id FROM users WHERE tenant_id = ? AND id = ? FOR UPDATE")) {
      statement.setLong(1, tenantId);
      statement.setLong(2, userId);
      try (ResultSet rows = statement.executeQuery()) { return rows.next(); }
    }
  }

  private static String readBinding(Connection connection, long tenantId, long userId) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(
        "SELECT incarnation FROM business_user_identity WHERE tenant_id = ? AND user_id = ? FOR UPDATE")) {
      statement.setLong(1, tenantId);
      statement.setLong(2, userId);
      try (ResultSet rows = statement.executeQuery()) { return rows.next() ? rows.getString(1) : null; }
    }
  }

  private static boolean registered(Connection connection, long tenantId, String value) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(
        "SELECT incarnation FROM business_user_incarnation_registry WHERE tenant_id = ? AND incarnation = ? FOR UPDATE")) {
      statement.setLong(1, tenantId);
      statement.setString(2, value);
      try (ResultSet rows = statement.executeQuery()) { return rows.next(); }
    }
  }

  private static boolean valid(Connection connection, String value) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(
        "SELECT CASE WHEN CHAR_LENGTH(?) = 36 AND OCTET_LENGTH(?) = 36 AND REGEXP_LIKE(?, ?) THEN 1 ELSE 0 END")) {
      statement.setString(1, value);
      statement.setString(2, value);
      statement.setString(3, value);
      statement.setString(4, PATTERN);
      try (ResultSet rows = statement.executeQuery()) { return rows.next() && rows.getInt(1) == 1; }
    }
  }
}
