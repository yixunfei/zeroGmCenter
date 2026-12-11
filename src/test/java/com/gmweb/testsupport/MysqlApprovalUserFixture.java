package com.gmweb.testsupport;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;

/** V57 lets the locked definer run the users triggers in each temporary approval schema. */
public final class MysqlApprovalUserFixture {
  private static final String DEFINER = "'gm_identity_def'@'%'";
  private static final String PRIVILEGES = "SELECT(id,tenant_id,business_incarnation),TRIGGER";

  private MysqlApprovalUserFixture() {}

  public static void grant(DataSource dataSource, String schema) throws SQLException {
    String target = quoteSchema(schema) + ".`users`";
    try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
      if (!schema.equals(connection.getCatalog())) throw new SQLException("Unexpected approval fixture schema");
      try (var account = statement.executeQuery(
          "SELECT account_locked FROM mysql.user WHERE user='gm_identity_def' AND host='%'")) {
        if (!account.next() || !"Y".equals(account.getString(1))) {
          throw new SQLException("Prepare the locked gm_identity_def account on the isolated MySQL fixture");
        }
      }
      statement.execute("GRANT " + PRIVILEGES + " ON " + target + " TO " + DEFINER);
    }
  }

  public static void dropSchema(Connection connection, String schema, boolean granted) throws SQLException {
    String target = quoteSchema(schema);
    try (var statement = connection.createStatement()) {
      try {
        if (granted) statement.execute("REVOKE " + PRIVILEGES + " ON " + target + ".`users` FROM " + DEFINER);
      } finally {
        statement.execute("DROP SCHEMA IF EXISTS " + target);
      }
    }
  }

  private static String quoteSchema(String schema) {
    if (!schema.matches("(?:H20_AW_D02_[a-f0-9]{12}|h20_dc_d01_[a-z0-9]+|H20_D[PR]_[a-z0-9]+)")) {
      throw new IllegalArgumentException("Expected a temporary approval schema");
    }
    return "`" + schema + "`";
  }
}
