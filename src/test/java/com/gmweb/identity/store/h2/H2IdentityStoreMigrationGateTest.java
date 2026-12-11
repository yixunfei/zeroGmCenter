package com.gmweb.identity.store.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

class H2IdentityStoreMigrationGateTest {
  @Test
  void upgradedBindingIsPreservedWhenOldSnapshotIsRejected() throws Exception {
    String url = "jdbc:h2:mem:d04_" + UUID.randomUUID() + ";MODE=MySQL";
    try (Connection installer = DriverManager.getConnection(url, "sa", "")) {
      flyway(url, "56").migrate();
      execute(installer, "INSERT INTO users(id,username,password,role,enabled,tenant_id) VALUES(901,'identity-fixture','unused','OPERATOR',TRUE,1)");
      Flyway current = flyway(url, "57");
      current.migrate();
      flyway(url, "57").validate();
      String password = UUID.randomUUID().toString();
      execute(installer, "CREATE USER identity_runtime PASSWORD '" + password + "'");
      execute(installer, "GRANT SELECT,INSERT,UPDATE ON users TO identity_runtime");
      execute(installer, "GRANT SELECT,INSERT ON business_user_identity TO identity_runtime");
      execute(installer, "GRANT SELECT,INSERT ON business_user_incarnation_registry TO identity_runtime");
      try (Connection writer = DriverManager.getConnection(url, "identity_runtime", password);
           Connection reader = DriverManager.getConnection(url, "identity_runtime", password)) {
        H2IdentityStore store = new H2IdentityStore();
        reader.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        reader.setAutoCommit(false);
        writer.setAutoCommit(false);
        assertEquals(0, countBindings(reader));
        assertEquals(H2IdentityStore.Result.ASSIGNED, store.assignFirst(writer, 1, 901));
        writer.commit();
        assertEquals(1, countBindings(writer));
        assertEquals(0, countBindings(reader), "reader must still have its prior snapshot");
        SQLException rejection = assertThrows(SQLException.class, () -> store.assignFirst(reader, 1, 901));
        assertEquals("45000", rejection.getSQLState());
        reader.commit();
        assertEquals(1, countBindings(writer));
      }
    }
  }

  private static Flyway flyway(String url, String target) {
    return Flyway.configure().dataSource(url, "sa", "")
        .locations("classpath:db/migration", "classpath:db/vendor/h2").target(target).load();
  }

  private static void execute(Connection connection, String sql) throws Exception {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static int countBindings(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement();
         ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM business_user_identity")) {
      rows.next();
      return rows.getInt(1);
    }
  }
}
