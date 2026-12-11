package com.gmweb.identity.store;

import java.sql.Connection;
import java.sql.SQLException;

/** Internal JDBC operation invoked only on the transaction owner's Hibernate connection. */
public interface IdentityStoreDialect {
  void preflight(Connection connection) throws SQLException;

  BusinessUserIdentityStore.Result assignFirst(Connection connection, long tenantId, long userId) throws SQLException;
}
