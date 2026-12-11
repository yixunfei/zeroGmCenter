package com.gmweb.identity.store.h2;

import java.sql.Connection;
import java.sql.SQLException;
import org.h2.api.Trigger;

public final class H2RegistryRowGuard implements Trigger {
  @Override public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
    if (oldRow != null) throw H2IdentityScope.denied();
    H2IdentityScope.registryRow(connection, newRow);
  }
}
