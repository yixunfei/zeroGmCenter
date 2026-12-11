package com.gmweb.identity.store.h2;

import java.sql.Connection;
import java.sql.SQLException;
import org.h2.api.Trigger;

/** Installed separately as a BEFORE INSERT statement trigger on each protected table. */
public final class H2InsertStatementGuard implements Trigger {
  private boolean binding;

  @Override public void init(Connection connection, String schema, String trigger, String table,
      boolean before, int type) throws SQLException {
    if (!before || type != Trigger.INSERT) throw H2IdentityScope.denied();
    if ("BUSINESS_USER_IDENTITY".equals(table)) binding = true;
    else if (!"BUSINESS_USER_INCARNATION_REGISTRY".equals(table)) throw H2IdentityScope.denied();
  }

  @Override public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
    if (oldRow != null || newRow != null) throw H2IdentityScope.denied();
    if (binding) H2IdentityScope.bindingStatement(connection);
    else H2IdentityScope.registryStatement(connection);
  }
}
