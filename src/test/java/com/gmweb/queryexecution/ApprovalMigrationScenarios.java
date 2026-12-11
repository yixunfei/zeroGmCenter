package com.gmweb.queryexecution;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V51 审批持久化基础迁移与 V52 摘要投影列的厂商无关场景（R5 §6/§10.2；R3 §3.3）。
 * H2 与真实 MySQL 各执行一次；每个场景使用空库：先迁移到 V50（既有基线），植入存量，
 * 再执行后续版本并断言门禁与列/索引。
 */
final class ApprovalMigrationScenarios {

  record ColumnSpec(int jdbcType, Integer size) {}

  static final Map<String, ColumnSpec> APPROVAL_COLUMNS = new LinkedHashMap<>();

  /** V52 摘要投影列（H20-EXPORT-APPROVAL-HTTP-SUMMARY / R1）；单独表列与既有 V51 列区分。 */
  static final String SUMMARY_COLUMN = "approval_summary_json";

  static final ColumnSpec SUMMARY_COLUMN_SPEC = new ColumnSpec(Types.VARCHAR, 4000);

  /** 合法指纹唯一允许形态：完整 64 位小写 hex（规范编码契约）。 */
  private static final String LOWERCASE_FINGERPRINT = "0123456789abcdef".repeat(4);

  static {
    APPROVAL_COLUMNS.put("approval_state", new ColumnSpec(Types.VARCHAR, 20));
    APPROVAL_COLUMNS.put("approval_fingerprint", new ColumnSpec(Types.VARCHAR, 64));
    APPROVAL_COLUMNS.put("approval_rules_version", new ColumnSpec(Types.VARCHAR, 64));
    APPROVAL_COLUMNS.put("allowed_max_rows", new ColumnSpec(Types.BIGINT, null));
    APPROVAL_COLUMNS.put("allowed_max_bytes", new ColumnSpec(Types.BIGINT, null));
    APPROVAL_COLUMNS.put("format", new ColumnSpec(Types.VARCHAR, 20));
    APPROVAL_COLUMNS.put("pending_expires_at", new ColumnSpec(Types.TIMESTAMP, null));
    APPROVAL_COLUMNS.put("approved_by", new ColumnSpec(Types.VARCHAR, 100));
    APPROVAL_COLUMNS.put("approved_at", new ColumnSpec(Types.TIMESTAMP, null));
    APPROVAL_COLUMNS.put("approval_valid_until", new ColumnSpec(Types.TIMESTAMP, null));
    APPROVAL_COLUMNS.put(SUMMARY_COLUMN, SUMMARY_COLUMN_SPEC);
  }

  private ApprovalMigrationScenarios() {}

  static void migrate(String url, String user, String password, String vendor, String target) {
    flyway(url, user, password, vendor, target).migrate();
  }

  /** 门禁中止后的处置重试：清除失败历史记录（H2 已整体回滚、MySQL 门禁首语句未产生半完成变更），再迁移。 */
  static void repairAndMigrate(String url, String user, String password, String vendor) {
    flyway(url, user, password, vendor, null).repair();
    flyway(url, user, password, vendor, null).migrate();
  }

  private static Flyway flyway(String url, String user, String password, String vendor, String target) {
    var configuration =
        Flyway.configure()
            .dataSource(url, user, password)
            .locations("classpath:db/migration", "classpath:db/vendor/" + vendor);
    if (target != null) configuration.target(MigrationVersion.fromVersion(target));
    return configuration.load();
  }

  static Connection connect(String url, String user, String password) throws Exception {
    return DriverManager.getConnection(url, user, password);
  }

  /** 空库全量迁移：V51/V52 均应用成功，审批列与索引的 JDBC 元数据逐项匹配。 */
  static void freshMigrateAppliesColumnsAndIndexes(String url, String user, String password, String vendor)
      throws Exception {
    migrate(url, user, password, vendor, null);
    var applied =
        java.util.Arrays.stream(flyway(url, user, password, vendor, null).info().all())
            .filter(
                migration ->
                    "51".equals(migration.getVersion().getVersion())
                        || "52".equals(migration.getVersion().getVersion()))
            .toList();
    assertThat(applied).hasSize(2);
    assertThat(applied)
        .allSatisfy(migration -> assertThat(migration.getState().isApplied()).isTrue());
    try (Connection connection = connect(url, user, password)) {
      assertApprovalColumns(connection.getMetaData());
      assertApprovalIndexes(connection.getMetaData());
      assertNoSummaryIndex(connection.getMetaData());
    }
  }

  /**
   * V52 摘要投影列：可空、VARCHAR(4000)、无索引、无默认值、无回填
   * （H20-EXPORT-APPROVAL-HTTP-SUMMARY / R1 反例："旧行 NULL 未回填"）。
   */
  static void summaryColumnIsNullableWithoutIndexOrBackfill(
      String url, String user, String password, String vendor) throws Exception {
    migrate(url, user, password, vendor, null);
    try (Connection connection = connect(url, user, password)) {
      DatabaseMetaData metaData = connection.getMetaData();
      String table = resolveTableName(metaData);
      boolean found = false;
      try (ResultSet columns = metaData.getColumns(null, null, table, null)) {
        while (columns.next()) {
          if (!SUMMARY_COLUMN.equalsIgnoreCase(columns.getString("COLUMN_NAME"))) continue;
          found = true;
          assertThat(columns.getInt("DATA_TYPE")).isEqualTo(SUMMARY_COLUMN_SPEC.jdbcType());
          assertThat(columns.getInt("COLUMN_SIZE")).isEqualTo(SUMMARY_COLUMN_SPEC.size());
          assertThat(columns.getInt("NULLABLE"))
              .as("摘要列必须可空：旧行保持 NULL")
              .isEqualTo(DatabaseMetaData.columnNullable);
          assertThat(columns.getString("COLUMN_DEF")).as("摘要列不得有默认值").isNull();
        }
      }
      assertThat(found).as("V52 column %s exists", SUMMARY_COLUMN).isTrue();
      assertNoSummaryIndex(metaData);

      // 列存活证据：合法 schema v1 JSON 可在 4000 字符内写入并原样读回。
      String summary = summaryJson();
      insertSummaryProbe(connection, "key-summary-probe", summary);
      try (ResultSet result =
          connection.createStatement().executeQuery(
              "SELECT approval_summary_json FROM dataset_execution_jobs"
                  + " WHERE request_key = 'key-summary-probe'")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getString(1)).isEqualTo(summary);
      }
    }
  }

  /** 与 {@code ApprovalSummaryCodec} 编码形态一致的示例（仅用于列存活探测，不复制 codec 语义）。 */
  private static String summaryJson() {
    return "{\"schema\":\"approval-summary-v1\",\"estimate\":{"
        + "\"rows\":{\"kind\":\"UNKNOWN\",\"value\":null,\"displayUpper\":500},"
        + "\"bytes\":{\"kind\":\"UNKNOWN\",\"value\":null,\"displayUpper\":4096}},"
        + "\"reasons\":[\"THRESHOLD_UNCONFIGURED\"],\"fieldProfile\":\"CLEAN\","
        + "\"scopeCategory\":\"SELF_SINGLE_GAME\",\"formatExecutable\":true}";
  }

  private static void insertSummaryProbe(Connection connection, String requestKey, String summary)
      throws Exception {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO dataset_execution_jobs"
                + " (tenant_id, game_id, owner, question_id, question_version, name, request_key,"
                + " spec_json, policy_stamp, status, approval_summary_json, created_at)"
                + " VALUES (1, 1, 'summary-owner', 1, 1, 'summary-probe', ?, '{}', 'summary-stamp',"
                + " 'QUEUED', ?, CURRENT_TIMESTAMP)")) {
      statement.setString(1, requestKey);
      statement.setString(2, summary);
      statement.executeUpdate();
    }
  }

  /** 摘要列只做单行读取：任何索引包含该列即视为越界（不得引入检索路径）。 */
  private static void assertNoSummaryIndex(DatabaseMetaData metaData) throws Exception {
    try (ResultSet indexInfo =
        metaData.getIndexInfo(null, null, resolveTableName(metaData), false, false)) {
      while (indexInfo.next()) {
        String column = indexInfo.getString("COLUMN_NAME");
        if (column == null) continue;
        assertThat(column.toLowerCase(java.util.Locale.ROOT))
            .as("index %s must not cover %s", indexInfo.getString("INDEX_NAME"), SUMMARY_COLUMN)
            .isNotEqualTo(SUMMARY_COLUMN);
      }
    }
  }

  /** 存量分治：V50 基线上的 QUEUED 转 FAILED 要求重建；历史终态仅标 NOT_REQUIRED，授权事实保持 NULL。 */
  static void stockDispositionKeepsAuthorizationFactsNull(String url, String user, String password, String vendor)
      throws Exception {
    migrate(url, user, password, vendor, "50");
    try (Connection connection = connect(url, user, password)) {
      for (String status : List.of("QUEUED", "SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED")) {
        insertLegacyRow(connection, "key-" + status, status);
      }
    }
    migrate(url, user, password, vendor, null);
    try (Connection connection = connect(url, user, password)) {
      Map<String, Map<String, Object>> rows = selectApprovalRows(connection);
      assertThat(rows).containsOnlyKeys("key-QUEUED", "key-SUCCEEDED", "key-FAILED", "key-CANCELLED", "key-EXPIRED");
      Map<String, Object> queued = rows.get("key-QUEUED");
      assertThat(queued.get("status")).isEqualTo("FAILED");
      assertThat(queued.get("failure")).isEqualTo("审批准入变更，请重新创建导出");
      assertThat(queued.get("finished_at")).as("QUEUED stock gains finished_at").isNotNull();
      for (Map<String, Object> row : rows.values()) {
        assertThat(row.get("approval_state")).isEqualTo("NOT_REQUIRED");
        for (String column : APPROVAL_COLUMNS.keySet()) {
          if (!column.equals("approval_state")) {
            assertThat(row.get(column)).as(column + " stays NULL on historical rows").isNull();
          }
        }
      }
    }
  }

  /** 门禁：存量 RUNNING 非零时迁移失败中止；处置后（按原协议终态化）重试成功并标历史。 */
  static void runningStockAbortsMigration(String url, String user, String password, String vendor)
      throws Exception {
    migrate(url, user, password, vendor, "50");
    try (Connection connection = connect(url, user, password)) {
      insertLegacyRow(connection, "key-RUNNING", "RUNNING");
    }
    assertThatThrownBy(() -> migrate(url, user, password, vendor, null))
        .as("migration must abort while RUNNING stock is non-zero")
        .hasMessageContaining("migration_gate_running_zero");
    try (Connection connection = connect(url, user, password)) {
      try (ResultSet result =
          connection.createStatement().executeQuery(
              "SELECT status FROM dataset_execution_jobs WHERE request_key = 'key-RUNNING'")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getString("status")).as("gate leaves RUNNING row untouched").isEqualTo("RUNNING");
      }
      connection.createStatement().executeUpdate(
          "UPDATE dataset_execution_jobs SET status = 'CANCELLED' WHERE request_key = 'key-RUNNING'");
    }
    repairAndMigrate(url, user, password, vendor);
    try (Connection connection = connect(url, user, password)) {
      Map<String, Map<String, Object>> rows = selectApprovalRows(connection);
      assertThat(rows.get("key-RUNNING").get("status")).isEqualTo("CANCELLED");
      assertThat(rows.get("key-RUNNING").get("approval_state")).isEqualTo("NOT_REQUIRED");
      assertApprovalColumns(connection.getMetaData());
    }
  }

  /**
   * 指纹约束反例（H20-PERSISTENCE-MYSQL-FINGERPRINT-CASE-01 修复验收）：
   * V51 迁移成功后，以真实 INSERT 验证 NULL 与合法 64 位小写 hex 通过；
   * 63/65 位、空串、大写 A-F（尤其 MySQL 默认非二进制排序规则）、含 g、含空格
   * 均被数据库 CHECK 真实拒绝（不检查 SQL 文本或 JDBC 元数据替代）；
   * approval_state 四枚举约束仍拒绝未知值。
   */
  static void fingerprintConstraintRejectsIllegalValues(String url, String user, String password, String vendor)
      throws Exception {
    migrate(url, user, password, vendor, null);
    try (Connection connection = connect(url, user, password)) {
      insertApprovalProbe(connection, "key-fp-null", null, null);
      insertApprovalProbe(connection, "key-fp-lowercase", LOWERCASE_FINGERPRINT, null);
      for (String illegal : List.of(
          "0".repeat(63),
          "0".repeat(65),
          "",
          "0123456789ABCDEF".repeat(4),
          "g123456789abcdef".repeat(4),
          "0123 56789abcdef".repeat(4))) {
        assertThatThrownBy(() -> insertApprovalProbe(connection, "key-fp-illegal", illegal, null))
            .as("database CHECK must reject fingerprint [%s]", illegal)
            .isInstanceOf(SQLException.class);
      }
      assertThatThrownBy(() -> insertApprovalProbe(connection, "key-state-illegal", null, "WAIVED"))
          .as("database CHECK must reject unknown approval_state [WAIVED]")
          .isInstanceOf(SQLException.class);
      try (ResultSet result =
          connection.createStatement().executeQuery(
              "SELECT request_key, approval_fingerprint, approval_state FROM dataset_execution_jobs"
                  + " WHERE request_key IN ('key-fp-null', 'key-fp-lowercase')")) {
        Map<String, String> fingerprints = new LinkedHashMap<>();
        while (result.next()) {
          fingerprints.put(result.getString("request_key"), result.getString("approval_fingerprint"));
        }
        assertThat(fingerprints).containsOnlyKeys("key-fp-null", "key-fp-lowercase");
        assertThat(fingerprints.get("key-fp-null")).isNull();
        assertThat(fingerprints.get("key-fp-lowercase")).isEqualTo(LOWERCASE_FINGERPRINT);
      }
    }
  }

  static void insertApprovalProbe(
      Connection connection, String requestKey, String fingerprint, String approvalState) throws Exception {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO dataset_execution_jobs"
                + " (tenant_id, game_id, owner, question_id, question_version, name, request_key,"
                + " spec_json, policy_stamp, status, approval_fingerprint, approval_state, created_at)"
                + " VALUES (1, 1, 'fp-owner', 1, 1, 'fingerprint-probe', ?, '{}', 'fp-stamp', 'QUEUED',"
                + " ?, ?, CURRENT_TIMESTAMP)")) {
      statement.setString(1, requestKey);
      statement.setString(2, fingerprint);
      statement.setString(3, approvalState);
      statement.executeUpdate();
    }
  }

  static void insertLegacyRow(Connection connection, String requestKey, String status) throws Exception {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO dataset_execution_jobs"
                + " (tenant_id, game_id, owner, question_id, question_version, name, request_key,"
                + " spec_json, policy_stamp, status, created_at)"
                + " VALUES (1, 1, 'legacy-owner', 1, 1, 'legacy', ?, '{}', 'legacy-stamp', ?, CURRENT_TIMESTAMP)")) {
      statement.setString(1, requestKey);
      statement.setString(2, status);
      statement.executeUpdate();
    }
  }

  private static Map<String, Map<String, Object>> selectApprovalRows(Connection connection) throws Exception {
    Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
    List<String> columns = new ArrayList<>();
    columns.add("status");
    columns.add("failure");
    columns.add("finished_at");
    columns.addAll(APPROVAL_COLUMNS.keySet());
    try (ResultSet result =
        connection.createStatement().executeQuery(
            "SELECT request_key, " + String.join(", ", columns) + " FROM dataset_execution_jobs")) {
      while (result.next()) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (String column : columns) row.put(column, result.getObject(column));
        rows.put(result.getString("request_key"), row);
      }
    }
    return rows;
  }

  /** H2（MySQL 模式）大写存储、MySQL 小写存储：表名/列名/索引名统一小写比较。 */
  private static String resolveTableName(DatabaseMetaData metaData) throws Exception {
    try (ResultSet tables = metaData.getTables(null, null, "%", new String[] {"TABLE"})) {
      while (tables.next()) {
        String name = tables.getString("TABLE_NAME");
        if ("dataset_execution_jobs".equalsIgnoreCase(name)) return name;
      }
    }
    throw new IllegalStateException("dataset_execution_jobs not found");
  }

  private static void assertApprovalColumns(DatabaseMetaData metaData) throws Exception {
    Map<String, ColumnSpec> actual = new LinkedHashMap<>();
    try (ResultSet columns = metaData.getColumns(null, null, resolveTableName(metaData), null)) {
      while (columns.next()) {
        String name = columns.getString("COLUMN_NAME").toLowerCase(java.util.Locale.ROOT);
        if (APPROVAL_COLUMNS.containsKey(name)) {
          actual.put(name, new ColumnSpec(columns.getInt("DATA_TYPE"), columns.getInt("COLUMN_SIZE")));
        }
      }
    }
    for (var expected : APPROVAL_COLUMNS.entrySet()) {
      ColumnSpec found = actual.get(expected.getKey());
      assertThat(found).as("column %s exists", expected.getKey()).isNotNull();
      assertThat(found.jdbcType()).as("column %s jdbc type", expected.getKey()).isEqualTo(expected.getValue().jdbcType());
      if (expected.getValue().size() != null) {
        assertThat(found.size()).as("column %s length", expected.getKey()).isEqualTo(expected.getValue().size());
      }
    }
  }

  private static void assertApprovalIndexes(DatabaseMetaData metaData) throws Exception {
    Map<String, Map<Short, String>> indexes = new LinkedHashMap<>();
    try (ResultSet indexInfo = metaData.getIndexInfo(null, null, resolveTableName(metaData), false, false)) {
      while (indexInfo.next()) {
        String name = indexInfo.getString("INDEX_NAME");
        if (name != null && name.toLowerCase(java.util.Locale.ROOT).startsWith("idx_dataset_job_approval")) {
          indexes
              .computeIfAbsent(name.toLowerCase(java.util.Locale.ROOT), key -> new LinkedHashMap<>())
              .put(
                  indexInfo.getShort("ORDINAL_POSITION"),
                  indexInfo.getString("COLUMN_NAME").toLowerCase(java.util.Locale.ROOT));
        }
      }
    }
    assertThat(indexes.get("idx_dataset_job_approval"))
        .containsExactly(entry((short) 1, "status"), entry((short) 2, "approval_state"), entry((short) 3, "approval_valid_until"));
    assertThat(indexes.get("idx_dataset_job_approval_pending"))
        .containsExactly(entry((short) 1, "approval_state"), entry((short) 2, "pending_expires_at"));
  }

  private static Map.Entry<Short, String> entry(short position, String column) {
    return Map.entry(position, column);
  }
}
