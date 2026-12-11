package com.gmweb.datasource.jdbc;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * H05-VERIFIED-CURSOR-FIXTURE-OWNERSHIP-01: exclusive, ownership-tracked acquisition and precise
 * release of this slice's own temporary MySQL schema and account (test scope only).
 *
 * <p>No pre-emptive DROP ever leaves this class. Creation uses plain {@code CREATE} (never
 * {@code IF NOT EXISTS}), so a name collision fails while the foreign resource stays untouched —
 * no adoption, no password reset, ownership is never inferred from a name. A resource joins the
 * owned registry only after its creating statement was confirmed; an unknown creation outcome
 * records the exact resource identity for manual handling instead of assuming ownership, and
 * never triggers cleanup. Release drops exactly the registered resources, each independently (one
 * failure never skips the rest), keeps the primary cause with the rest suppressed, and is safe to
 * repeat (a failed drop is reported, not blindly retried). Identifiers are strictly whitelisted;
 * passwords never appear in messages.
 */
final class MySQLFixtureOwner {
  private static final Pattern IDENTIFIER = Pattern.compile("[a-z0-9_]{1,64}");
  private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.\\-_%]{1,255}");
  private static final Pattern PASSWORD = Pattern.compile("[0-9a-f]{32,128}");

  private static final String DATABASE = "DATABASE ";
  private static final String USER = "USER ";

  private final List<String> owned = new ArrayList<>();
  private final List<String> unresolved = new ArrayList<>();

  /** Creates the schema; a collision refuses loudly and the existing schema stays untouched. */
  void createDatabase(Statement admin, String schema) {
    requireIdentifier(schema);
    try {
      admin.execute("CREATE DATABASE " + schema);
    } catch (SQLException failure) {
      if (failure.getErrorCode() == 1007) // ER_DB_CREATE_EXISTS: a foreign resource owns that name
        throw new IllegalStateException("同名 schema 已存在：拒绝碰撞、不采用、不清理原资源（" + schema + "）", failure);
      unresolved.add(DATABASE + schema);
      throw new IllegalStateException("schema 创建结果未知：未假定所有权、未清理，资源身份已登记待人工处理（" + schema + "）", failure);
    }
    owned.add(DATABASE + schema); // only a confirmed creation grants ownership
  }

  /** Creates the account with a fresh password; a collision refuses and never resets credentials. */
  void createUser(Statement admin, String user, String host, String password) {
    requireIdentifier(user);
    requireHost(host);
    requirePassword(password);
    try {
      admin.execute("CREATE USER '" + user + "'@'" + host + "' IDENTIFIED BY '" + password + "'");
    } catch (SQLException failure) {
      if (failure.getErrorCode() == 1396) // ER_CANNOT_USER: the account already exists elsewhere
        throw new IllegalStateException("同名账号已存在：拒绝碰撞、不重置密码、不清理原资源（" + user + "@" + host + "）", failure);
      unresolved.add(USER + "'" + user + "'@'" + host + "'");
      throw new IllegalStateException("账号创建结果未知：未假定所有权、未清理，资源身份已登记待人工处理（" + user + "@" + host + "）", failure);
    }
    owned.add(USER + "'" + user + "'@'" + host + "'");
  }

  /** Grants the account its own schema only; ownership was already confirmed at creation time. */
  void grantAllOnSchema(Statement admin, String schema, String user, String host) throws SQLException {
    requireIdentifier(schema);
    requireIdentifier(user);
    requireHost(host);
    admin.execute("GRANT ALL PRIVILEGES ON `" + schema + "`.* TO '" + user + "'@'" + host + "'");
  }

  /**
   * Drops exactly the confirmed-owned resources, each independently; the first failure stays the
   * primary cause, later ones ride suppressed. The registry clears even on failure: a failed drop
   * is reported for manual handling, never silently retried. A second call is a no-op.
   */
  void release(Statement admin) throws SQLException {
    SQLException primary = null;
    for (String resource : owned) {
      try {
        if (resource.startsWith(DATABASE)) admin.execute("DROP DATABASE " + resource.substring(DATABASE.length()));
        else if (resource.startsWith(USER)) admin.execute("DROP USER " + resource.substring(USER.length()));
      } catch (SQLException failure) {
        if (primary == null) primary = failure; else primary.addSuppressed(failure);
      }
    }
    owned.clear();
    if (primary != null) throw primary;
  }

  /** Exact identities whose creation outcome stayed unknown; for manual handling only. */
  List<String> unresolvedIdentities() { return List.copyOf(unresolved); }

  List<String> ownedIdentities() { return List.copyOf(owned); }

  private static void requireIdentifier(String value) {
    if (value == null || !IDENTIFIER.matcher(value).matches())
      throw new IllegalArgumentException("夹具标识符不在白名单内，拒绝执行");
  }

  private static void requireHost(String value) {
    if (value == null || !HOST.matcher(value).matches())
      throw new IllegalArgumentException("夹具主机名不在白名单内，拒绝执行");
  }

  private static void requirePassword(String value) {
    if (value == null || !PASSWORD.matcher(value).matches())
      throw new IllegalArgumentException("夹具密码必须是一次性随机 hex，拒绝执行");
  }
}
