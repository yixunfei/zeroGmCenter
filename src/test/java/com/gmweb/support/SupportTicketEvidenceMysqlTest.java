package com.gmweb.support;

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

@EnabledIfEnvironmentVariable(named = "GM_SUPPORT_EVIDENCE_MYSQL", matches = ".+")
class SupportTicketEvidenceMysqlTest extends SupportTicketEvidenceTest {
  private record Database(String url, String username, String password) {}

  @DynamicPropertySource static void database(DynamicPropertyRegistry properties) throws Exception {
    var database = freshDatabase();
    properties.add("spring.datasource.url", database::url);
    properties.add("spring.datasource.username", database::username);
    properties.add("spring.datasource.password", database::password);
  }

  private static Database freshDatabase() throws Exception {
    var config = new ObjectMapper().readTree(Files.readString(Path.of(System.getenv("GM_SUPPORT_EVIDENCE_MYSQL"))));
    String adminUrl = config.path("url").asText(), username = config.path("username").asText();
    String password = Files.readString(Path.of(config.path("passwordFile").asText())).trim();
    String schema = "support_evidence_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    try (var connection = DriverManager.getConnection(adminUrl, username, password); var statement = connection.createStatement()) {
      statement.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
      statement.execute("GRANT SELECT,INSERT,UPDATE,TRIGGER,EXECUTE ON " + schema + ".* TO 'gm_identity_def'@'%'");
    }
    System.out.println("support-evidence-isolated-schema=" + schema);
    int slash = adminUrl.indexOf('/', "jdbc:mysql://".length()), query = adminUrl.indexOf('?', slash);
    return new Database(adminUrl.substring(0, slash + 1) + schema + (query < 0 ? "" : adminUrl.substring(query)), username, password);
  }

  @Test void v95UpgradeRetainsTicketHistoryWorkflowAssociationAndExactClocks() throws Exception {
    var database = freshDatabase();
    var flyway = Flyway.configure().dataSource(database.url(), database.username(), database.password())
        .locations("classpath:db/migration", "classpath:db/vendor/mysql");
    flyway.target("95").load().migrate();
    try (var connection = DriverManager.getConnection(database.url(), database.username(), database.password()); var statement = connection.createStatement()) {
      statement.executeUpdate("INSERT INTO support_tickets(id,tenant_id,created_by_id,created_by,request_key,request_hash,player_id,title,description,status,version,created_at,updated_at) VALUES(999001,1,999005,'prior-reviewer','prior-ticket-key','prior-hash',999006,'原工单','原说明','IN_PROGRESS',7,'2020-02-03 04:05:06.123456','2020-02-03 04:05:07.234567')");
      statement.executeUpdate("INSERT INTO support_ticket_entries(tenant_id,ticket_id,actor_id,actor,request_key,request_hash,body,from_status,to_status,created_at) VALUES(1,999001,999005,'prior-reviewer','prior-entry-key','prior-hash','原处理记录','OPEN','IN_PROGRESS','2020-02-03 04:05:07.234567')");
      statement.executeUpdate("INSERT INTO workflow_definitions(id,tenant_id,workflow_key,version,definition_json,status,published_version) VALUES(999002,1,'prior-frozen',1,'{}','PUBLISHED',1)");
      statement.executeUpdate("INSERT INTO workflow_instances(id,tenant_id,definition_id,business_type,business_key,status,idempotency_key,actor,deadline_at,variables_json,runtime_mode) VALUES(999003,1,999002,'support-ticket-review','999001','SUCCEEDED','prior-workflow-key','prior-reviewer','2020-02-04 04:05:06.456789','{\"ticketId\":\"999001\"}','GRAPH')");
      statement.executeUpdate("INSERT INTO workflow_tasks(tenant_id,instance_id,node_key,node_type,status,started_at,escalated_at) VALUES(1,999003,'prior-review','APPROVAL','APPROVED','2020-02-03 04:05:06.275123',NULL)");
      statement.executeUpdate("INSERT INTO support_ticket_workflows(tenant_id,ticket_id,actor_id,actor,reason,ticket_version,request_key,request_hash,workflow_id,definition_key,definition_version,created_at) VALUES(1,999001,999005,'prior-reviewer','原独立申请',6,'prior-binding-key','prior-hash',999003,'prior-frozen',1,'2020-02-03 04:05:07.234567')");
    }
    flyway.target("96").load().migrate();
    try (var connection = DriverManager.getConnection(database.url(), database.username(), database.password()); var statement = connection.createStatement()) {
      try (var rows = statement.executeQuery("SELECT title,description,status,version,DATE_FORMAT(created_at,'%Y-%m-%d %H:%i:%s.%f') FROM support_tickets WHERE id=999001")) {
        assertThat(rows.next()).isTrue(); assertThat(rows.getString(1)).isEqualTo("原工单"); assertThat(rows.getString(2)).isEqualTo("原说明");
        assertThat(rows.getString(3)).isEqualTo("IN_PROGRESS"); assertThat(rows.getLong(4)).isEqualTo(7); assertThat(rows.getString(5)).isEqualTo("2020-02-03 04:05:06.123456");
      }
      try (var rows = statement.executeQuery("SELECT body FROM support_ticket_entries WHERE ticket_id=999001")) { rows.next(); assertThat(rows.getString(1)).isEqualTo("原处理记录"); }
      try (var rows = statement.executeQuery("SELECT actor,reason,ticket_version,workflow_id,definition_key FROM support_ticket_workflows WHERE ticket_id=999001")) {
        assertThat(rows.next()).isTrue(); assertThat(rows.getString(1)).isEqualTo("prior-reviewer"); assertThat(rows.getString(2)).isEqualTo("原独立申请");
        assertThat(rows.getLong(3)).isEqualTo(6); assertThat(rows.getLong(4)).isEqualTo(999003); assertThat(rows.getString(5)).isEqualTo("prior-frozen");
      }
      try (var rows = statement.executeQuery("SELECT status,variables_json,DATE_FORMAT(deadline_at,'%Y-%m-%d %H:%i:%s.%f') FROM workflow_instances WHERE id=999003")) {
        rows.next(); assertThat(rows.getString(1)).isEqualTo("SUCCEEDED"); assertThat(rows.getString(2)).isEqualTo("{\"ticketId\":\"999001\"}"); assertThat(rows.getString(3)).isEqualTo("2020-02-04 04:05:06.456789");
      }
      try (var rows = statement.executeQuery("SELECT DATE_FORMAT(started_at,'%Y-%m-%d %H:%i:%s.%f'),escalated_at FROM workflow_tasks WHERE instance_id=999003")) {
        rows.next(); assertThat(rows.getString(1)).isEqualTo("2020-02-03 04:05:06.275123"); assertThat(rows.getObject(2)).isNull();
      }
      for (String table : java.util.List.of("support_ticket_evidence", "support_evidence_budgets"))
        try (var rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) { rows.next(); assertThat(rows.getLong(1)).isZero(); }
    }
  }
}
