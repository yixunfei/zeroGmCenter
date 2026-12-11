package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Inherits the actual authorization, worker, HTTP and transaction matrix on a fresh MySQL schema. */
@EnabledIfEnvironmentVariable(named = "GM_WORKFLOW_ESCALATION_MYSQL", matches = ".+")
class WorkflowApprovalEscalationMysqlTest extends WorkflowApprovalEscalationTest {
  @DynamicPropertySource static void database(DynamicPropertyRegistry properties) throws Exception {
    var config = new ObjectMapper().readTree(Files.readString(Path.of(System.getenv("GM_WORKFLOW_ESCALATION_MYSQL"))));
    String adminUrl = config.path("url").asText();
    String username = config.path("username").asText();
    String password = Files.readString(Path.of(config.path("passwordFile").asText())).trim();
    String schema = "wf_escalation_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    try (var connection = DriverManager.getConnection(adminUrl, username, password); var statement = connection.createStatement()) {
      statement.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
      statement.execute("GRANT SELECT,INSERT,UPDATE,TRIGGER,EXECUTE ON " + schema + ".* TO 'gm_identity_def'@'%'");
    }
    System.out.println("workflow-escalation-isolated-schema=" + schema);
    int slash = adminUrl.indexOf('/', "jdbc:mysql://".length());
    int query = adminUrl.indexOf('?', slash);
    String url = adminUrl.substring(0, slash + 1) + schema + (query < 0 ? "" : adminUrl.substring(query));
    Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration", "classpath:db/vendor/mysql")
        .target("93").load().migrate();
    priorClockRecords(url, username, password);
    properties.add("spring.datasource.url", () -> url);
    properties.add("spring.datasource.username", () -> username);
    properties.add("spring.datasource.password", () -> password);
  }

  private static void priorClockRecords(String url, String username, String password) throws Exception {
    try (var connection = DriverManager.getConnection(url, username, password); var statement = connection.createStatement()) {
      statement.executeUpdate("INSERT INTO workflow_definitions(tenant_id,workflow_key,version,definition_json,status,published_version) VALUES(1,'clock-v93-proof',1,'{\"nodes\":[{\"key\":\"prior-review\",\"type\":\"APPROVAL\"}]}','PUBLISHED',1)");
      long definition; try (var rows = statement.executeQuery("SELECT LAST_INSERT_ID()")) { rows.next(); definition = rows.getLong(1); }
      statement.executeUpdate("INSERT INTO workflow_instances(tenant_id,definition_id,business_type,business_key,status,idempotency_key,actor,deadline_at) VALUES(1,"
          + definition + ",'support-review','clock-v93-proof','SUCCEEDED','clock-v93-proof','prior-reviewer','2020-02-04 04:05:06')");
      long instance; try (var rows = statement.executeQuery("SELECT LAST_INSERT_ID()")) { rows.next(); instance = rows.getLong(1); }
      statement.executeUpdate("INSERT INTO workflow_tasks(tenant_id,instance_id,node_key,node_type,status,approvals_required,approvals_received,started_at,escalated_at) VALUES(1,"
          + instance + ",'prior-review','APPROVAL','APPROVED',1,1,'2020-02-03 04:05:06','2020-02-03 04:05:10')");
      statement.executeUpdate("INSERT INTO workflow_tasks(tenant_id,instance_id,node_key,node_type,status,started_at,escalated_at) VALUES(1,"
          + instance + ",'prior-null','END','SUCCEEDED',NULL,NULL)");
    }
  }

  @Test void v93UpgradePreservesPriorClockInstantsNullsAndBusinessRecords() {
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE version='94' AND success=1", Integer.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND DATETIME_PRECISION=6 AND ((TABLE_NAME='workflow_tasks' AND COLUMN_NAME IN ('started_at','escalated_at')) OR (TABLE_NAME='workflow_instances' AND COLUMN_NAME='deadline_at'))", Integer.class)).isEqualTo(3);
    var instance = jdbc.queryForMap("SELECT id,status,actor,DATE_FORMAT(deadline_at,'%Y-%m-%d %H:%i:%s.%f') AS instant_value FROM workflow_instances WHERE business_key='clock-v93-proof'");
    assertThat(instance.get("status")).isEqualTo("SUCCEEDED"); assertThat(instance.get("actor")).isEqualTo("prior-reviewer");
    assertThat(instance.get("instant_value")).isEqualTo("2020-02-04 04:05:06.000000");
    var task = jdbc.queryForMap("SELECT status,approvals_received,DATE_FORMAT(started_at,'%Y-%m-%d %H:%i:%s.%f') AS started,DATE_FORMAT(escalated_at,'%Y-%m-%d %H:%i:%s.%f') AS escalated FROM workflow_tasks WHERE instance_id=? AND node_key='prior-review'", instance.get("id"));
    assertThat(task.get("status")).isEqualTo("APPROVED"); assertThat(((Number) task.get("approvals_received")).intValue()).isEqualTo(1);
    assertThat(task.get("started")).isEqualTo("2020-02-03 04:05:06.000000"); assertThat(task.get("escalated")).isEqualTo("2020-02-03 04:05:10.000000");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM workflow_tasks WHERE instance_id=? AND node_key='prior-null' AND started_at IS NULL AND escalated_at IS NULL", Integer.class, instance.get("id"))).isEqualTo(1);
  }
}
