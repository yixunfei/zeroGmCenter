package com.gmweb.identity.store.h2;

import com.gmweb.identity.store.BusinessUserIdentityStore.Result;
import com.gmweb.identity.store.IdentityStoreDialect;
import java.sql.Connection;
import java.sql.SQLException;

/** Loaded only for the embedded H2 dialect. */
public final class H2IdentityDialect implements IdentityStoreDialect {
  private final H2IdentityStore store = new H2IdentityStore();

  @Override
  public void preflight(Connection connection) throws SQLException {
    H2IdentityStore.requireAssignmentTransaction(connection);
  }

  @Override
  public Result assignFirst(Connection connection, long tenantId, long userId) throws SQLException {
    return Result.valueOf(store.assignFirst(connection, tenantId, userId).name());
  }
}
