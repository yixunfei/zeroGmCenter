package com.gmweb.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Reuses the worker fixture with the full migration set on an isolated MySQL server. */
@EnabledIfEnvironmentVariable(named = "GM_IDENTITY_D03_PORT", matches = "[0-9]{1,5}")
class LegacyExportExecutionSubjectMysqlTest extends LegacyExportExecutionSubjectTest {
  @DynamicPropertySource
  static void mysql(DynamicPropertyRegistry properties) throws Exception {
    String base = "jdbc:mysql://127.0.0.1:" + System.getenv("GM_IDENTITY_D03_PORT") + "/";
    Path secrets = Path.of(System.getenv("GM_IDENTITY_MYSQL_SECRETS"));
    String installer = Files.readString(secrets.resolve("root-password.txt")).strip();
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    String schema = "h20_exec_subject_" + suffix;
    String user = "exec_subject_" + suffix;
    String account = "'" + user + "'@'%'";
    String password = UUID.randomUUID() + "!" + UUID.randomUUID();
    String testUrl = base + schema;
    try (var connection = DriverManager.getConnection(base, "root", installer);
         var statement = connection.createStatement()) {
      try (var result = statement.executeQuery(
          "SELECT account_locked FROM mysql.user WHERE user='gm_identity_def' AND host='%'")) {
        if (!result.next() || !"Y".equals(result.getString(1))) {
          throw new IllegalStateException("Isolated MySQL requires the locked V57 definer");
        }
      }
      statement.executeUpdate("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4");
      Flyway flyway = Flyway.configure().dataSource(testUrl, "root", installer)
          .locations("classpath:db/migration", "classpath:db/vendor/mysql").load();
      flyway.migrate();
      flyway.validate();
      try (var create = connection.prepareStatement("CREATE USER " + account + " IDENTIFIED BY ?")) {
        create.setString(1, password);
        create.executeUpdate();
      }
      statement.executeUpdate("GRANT SELECT(id,tenant_id,business_incarnation),TRIGGER ON "
          + schema + ".users TO 'gm_identity_def'@'%'");
      statement.executeUpdate("GRANT SELECT,INSERT,UPDATE,DELETE ON " + schema + ".* TO " + account);
    }
    System.out.println("EXECUTION_SUBJECT_MYSQL_SCHEMA=" + schema);
    properties.add("spring.datasource.url", () -> testUrl);
    properties.add("spring.datasource.username", () -> user);
    properties.add("spring.datasource.password", () -> password);
    properties.add("spring.datasource.hikari.connection-init-sql", () -> "SET time_zone = '+00:00'");
    properties.add("spring.flyway.enabled", () -> "false");
  }
}
