package com.gmweb.queryexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * V51/V52 审批迁移的真实 MySQL 执行轮（local-docker-test-env）。
 * 每个场景使用本轮唯一临时 schema，结束后仅删除本轮创建的 schema。
 */
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
class ApprovalFoundationMigrationMysqlTest {

  private String adminUrl;
  private String username;
  private String password;
  private String schema;

  @BeforeEach
  void createIsolatedSchema() throws Exception {
    var descriptor =
        new ObjectMapper().readTree(Files.readString(Path.of(System.getenv("GM_PLATFORM_MYSQL"))));
    adminUrl = descriptor.path("url").asText();
    username = descriptor.path("username").asText();
    password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    schema = "h20_pf_d01_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    try (Connection connection = ApprovalMigrationScenarios.connect(adminUrl, username, password)) {
      connection.createStatement().executeUpdate("CREATE SCHEMA `" + schema + "`");
    }
  }

  @AfterEach
  void dropIsolatedSchema() throws Exception {
    try (Connection connection = ApprovalMigrationScenarios.connect(adminUrl, username, password)) {
      connection.createStatement().executeUpdate("DROP SCHEMA IF EXISTS `" + schema + "`");
    }
  }

  private String schemaUrl() {
    String base = adminUrl.substring(0, adminUrl.indexOf('/', "jdbc:mysql://".length() + 1));
    return base + "/" + schema + "?useSSL=false&allowPublicKeyRetrieval=true";
  }

  @Test
  void freshMigrateAppliesApprovalColumnsAndIndexesOnMysql() throws Exception {
    ApprovalMigrationScenarios.freshMigrateAppliesColumnsAndIndexes(
        schemaUrl(), username, password, "mysql");
  }

  @Test
  void queuedStockFailsAndTerminalHistoryMarkedNotRequiredOnMysql() throws Exception {
    ApprovalMigrationScenarios.stockDispositionKeepsAuthorizationFactsNull(
        schemaUrl(), username, password, "mysql");
  }

  @Test
  void runningStockAbortsMigrationUntilHandledOnMysql() throws Exception {
    ApprovalMigrationScenarios.runningStockAbortsMigration(schemaUrl(), username, password, "mysql");
  }

  @Test
  void fingerprintConstraintRejectsIllegalValuesOnMysql() throws Exception {
    ApprovalMigrationScenarios.fingerprintConstraintRejectsIllegalValues(
        schemaUrl(), username, password, "mysql");
  }

  @Test
  void summaryColumnIsNullableWithoutIndexOrBackfillOnMysql() throws Exception {
    ApprovalMigrationScenarios.summaryColumnIsNullableWithoutIndexOrBackfill(
        schemaUrl(), username, password, "mysql");
  }
}
