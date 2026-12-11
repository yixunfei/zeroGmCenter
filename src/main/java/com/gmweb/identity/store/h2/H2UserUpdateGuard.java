package com.gmweb.identity.store.h2;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.h2.api.Trigger;

public final class H2UserUpdateGuard implements Trigger {
  private int id = -1;
  private int tenantId = -1;

  @Override public void init(Connection connection, String schema, String trigger, String table,
      boolean before, int type) throws SQLException {
    if (!before || type != Trigger.UPDATE || !"USERS".equals(table)) throw H2IdentityScope.denied();
    try (ResultSet columns = connection.getMetaData().getColumns(null, schema, table, null)) {
      while (columns.next()) {
        String name = columns.getString("COLUMN_NAME");
        if ("ID".equals(name)) id = columns.getInt("ORDINAL_POSITION") - 1;
        if ("TENANT_ID".equals(name)) tenantId = columns.getInt("ORDINAL_POSITION") - 1;
      }
    }
    if (id < 0 || tenantId < 0) throw H2IdentityScope.denied();
  }

  @Override public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
    if (oldRow == null || newRow == null || !Objects.equals(oldRow[id], newRow[id])
        || !Objects.equals(oldRow[tenantId], newRow[tenantId])) throw H2IdentityScope.denied();
  }
}
