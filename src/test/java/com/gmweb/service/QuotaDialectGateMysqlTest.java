package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * 方言门禁 MySQL 侧（QUOTA-GOVERNANCE QG-3，设计 R2 §9.2）：与 H2 完全相同的原始 JDBC 用例在真实
 * MySQL 8.x 上执行，记录产品版本、隔离级别、异常类别与清理结果。
 *
 * <p>Use GM_PLATFORM_MYSQL to select a dedicated MySQL test instance.
 */
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
class QuotaDialectGateMysqlTest {
  private static final String SCHEMA =
      "QG3_D02_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

  private static String adminUrl;
  private static String username;
  private static String password;
  private static QuotaDialectGateScenarios.Target target;

  @BeforeAll
  static void createIsolatedSchema() throws Exception {
    JsonNode descriptor =
        JsonMapper.builder().build().readTree(Path.of(System.getenv("GM_PLATFORM_MYSQL")).toFile());
    adminUrl = descriptor.get("url").asText();
    username = descriptor.get("username").asText();
    password = Files.readString(Path.of(descriptor.get("passwordFile").asText())).trim();
    try (Connection connection = admin()) {
      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate("CREATE SCHEMA `" + SCHEMA + "`");
      }
    }
    String base = adminUrl.substring(0, adminUrl.indexOf('/', "jdbc:mysql://".length() + 1));
    target =
        new QuotaDialectGateScenarios.Target(
            base + "/" + SCHEMA + "?useSSL=false&allowPublicKeyRetrieval=true",
            username,
            password,
            "mysql");
  }

  @AfterAll
  static void dropIsolatedSchemaAndVerifyNoResidue() throws Exception {
    if (target == null) return;
    try (Connection connection = admin()) {
      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate("DROP SCHEMA IF EXISTS `" + SCHEMA + "`");
      }
      try (Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "select count(*) from information_schema.schemata where schema_name like 'QG3_D02_%'")) {
        rows.next();
        assertThat(rows.getLong(1)).as("本轮 schema 必须清理干净").isZero();
      }
    }
  }

  private static Connection admin() throws Exception {
    return DriverManager.getConnection(adminUrl, username, password);
  }

  @Test
  void reportsMysqlVersionAndIsolationLevel() throws Exception {
    String version = QuotaDialectGateScenarios.productVersion(target);
    int isolation = QuotaDialectGateScenarios.transactionIsolation(target);

    assertThat(version).containsIgnoringCase("MySQL").contains("8.");
    // InnoDB 默认 REPEATABLE READ(4)；记录实际值，不据此推断应用语义。
    assertThat(isolation).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
    System.out.println("[qg3-dialect] isolation=" + isolation);
  }

  @Test
  void tenantRowForUpdateBlocksASecondConnection() throws Exception {
    assertThat(QuotaDialectGateScenarios.forUpdateOnTenantRowBlocksSecondConnection(target))
        .contains("阻塞成立");
  }

  @Test
  void settingsRowForUpdateBlocksASecondConnection() throws Exception {
    assertThat(QuotaDialectGateScenarios.forUpdateOnSettingsRowBlocksSecondConnection(target))
        .contains("阻塞成立");
  }

  @Test
  void missingSettingsRowLockedReadReturnsNoRow() throws Exception {
    assertThat(QuotaDialectGateScenarios.lockedReadOfMissingSettingsRowReturnsNoRow(target))
        .contains("0 行");
  }

  @Test
  void conditionalUpdateReportsZeroOrOneRow() throws Exception {
    assertThat(QuotaDialectGateScenarios.conditionalUpdateReportsZeroOrOneRow(target))
        .contains("0 行", "1 行");
  }

  @Test
  void checkConstraintRejectsNonPositiveDefault() throws Exception {
    // 方言差异如实记录：MySQL 8.4 对 CHECK 违反返回 errorCode 3819 + SQLState HY000，
    // H2 返回 23513；两边的“拒绝 + 原值保持”语义一致，Java 写入校验仍是权威（设计 R2 §9.2）。
    assertThat(QuotaDialectGateScenarios.checkConstraintRejectsNonPositiveDefault(target))
        .contains("CHECK 拒绝非正值", "SQLState=HY000", "errorCode=3819");
  }

  @Test
  void uniqueConflictOnUsageKeyPropagates() throws Exception {
    assertThat(QuotaDialectGateScenarios.uniqueConflictOnUsageKeyPropagates(target))
        .contains("SQLState=23");
  }

  @Test
  void fixedLockOrderCompletesForTwoConnections() throws Exception {
    assertThat(QuotaDialectGateScenarios.fixedLockOrderCompletesForTwoConnections(target))
        .contains("used_rows=25");
  }

  @Test
  void reverseLockOrderYieldsLockFailureAndRollback() throws Exception {
    assertThat(QuotaDialectGateScenarios.reverseLockOrderYieldsLockFailureAndRollback(target))
        .contains("反向锁序");
  }
}
