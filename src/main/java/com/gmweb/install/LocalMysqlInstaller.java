package com.gmweb.install;

import java.sql.DriverManager;
import java.util.ArrayList;
import org.flywaydb.core.Flyway;

/** One-shot installer for the dedicated MySQL service in compose.local.yaml. */
public final class LocalMysqlInstaller {
  private static final String URL = "jdbc:mysql://mysql:3306/gmweb?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC";
  private static final String OWNER = " TO 'gm_identity_def'@'%'";
  private static final String APP = " TO 'gmapp'@'%'";

  public static void main(String[] args) throws Exception {
    String password = System.getenv("INSTALL_PASSWORD");
    var flyway = Flyway.configure().dataSource(URL, "root", password)
        .locations("classpath:db/migration", "classpath:db/vendor/mysql").load();
    flyway.migrate();
    flyway.validate();
    try (var db = DriverManager.getConnection(URL, "root", password); var sql = db.createStatement()) {
      sql.execute("GRANT SELECT(id,tenant_id,business_incarnation),UPDATE(business_incarnation),TRIGGER ON gmweb.users" + OWNER);
      sql.execute("GRANT SELECT(incarnation,tenant_id),INSERT(incarnation,tenant_id) ON gmweb.business_user_incarnation_registry" + OWNER);
      sql.execute("GRANT EXECUTE ON PROCEDURE gmweb.gm_identity_v4_next" + OWNER);
      sql.execute("GRANT EXECUTE ON PROCEDURE gmweb.gm_identity_assign_first" + OWNER);
      sql.execute("GRANT EXECUTE ON PROCEDURE gmweb.gm_identity_assign_first" + APP);
      sql.execute("GRANT SELECT ON gmweb.business_user_incarnation_registry" + APP);
      String fields = "username,password,role,enabled,tenant_id,updated_at,failed_login_attempts,locked_until,permission_version";
      sql.execute("GRANT SELECT,INSERT(id," + fields + "),UPDATE(" + fields + ") ON gmweb.users" + APP);
      var tables = new ArrayList<String>();
      try (var rows = sql.executeQuery("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='gmweb' "
          + "AND TABLE_TYPE='BASE TABLE' AND TABLE_NAME NOT IN ('users','business_user_incarnation_registry','flyway_schema_history','audit_logs')")) {
        while (rows.next()) tables.add(rows.getString(1));
      }
      sql.execute("GRANT SELECT,INSERT ON gmweb.audit_logs" + APP);
      for (String table : tables) {
        sql.execute("GRANT SELECT,INSERT,UPDATE,DELETE ON gmweb.`" + table.replace("`", "``") + "`" + APP);
      }
    }
  }
}
