package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 方言门禁 H2 侧（QUOTA-GOVERNANCE QG-3，设计 R2 §9.2）：在 {@code MODE=MySQL} 的 H2 上执行与
 * MySQL 完全相同的原始 JDBC 用例，确认两种方言对同一契约给出可比较的观察。
 *
 * <p>证据边界：本类只回答方言行为，不回答应用层语义（后者见
 * {@link QuotaGovernanceConcurrencyH2Test}）。H2 不是 MySQL 的替代品，两边的观察分别记录。
 */
class QuotaDialectGateH2Test {
  private static final QuotaDialectGateScenarios.Target TARGET =
      new QuotaDialectGateScenarios.Target(
          "jdbc:h2:mem:quota-dialect-gate;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "", "h2");

  @BeforeEach
  void reset() throws Exception {
    QuotaDialectGateScenarios.prepare(TARGET);
  }

  @Test
  void reportsTheDatabaseProductAndIsolationLevel() throws Exception {
    String version = QuotaDialectGateScenarios.productVersion(TARGET);
    int isolation = QuotaDialectGateScenarios.transactionIsolation(TARGET);

    assertThat(version).containsIgnoringCase("H2");
    // H2 默认 READ_COMMITTED(2)；锁定读在两种隔离级别下都是当前读，此处只记录实际值。
    assertThat(isolation).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
    System.out.println("[qg3-dialect] isolation=" + isolation);
  }

  @Test
  void tenantRowForUpdateBlocksASecondConnection() throws Exception {
    assertThat(QuotaDialectGateScenarios.forUpdateOnTenantRowBlocksSecondConnection(TARGET))
        .contains("阻塞成立");
  }

  @Test
  void settingsRowForUpdateBlocksASecondConnection() throws Exception {
    assertThat(QuotaDialectGateScenarios.forUpdateOnSettingsRowBlocksSecondConnection(TARGET))
        .contains("阻塞成立");
  }

  @Test
  void missingSettingsRowLockedReadReturnsNoRow() throws Exception {
    assertThat(QuotaDialectGateScenarios.lockedReadOfMissingSettingsRowReturnsNoRow(TARGET))
        .contains("0 行");
  }

  @Test
  void conditionalUpdateReportsZeroOrOneRow() throws Exception {
    assertThat(QuotaDialectGateScenarios.conditionalUpdateReportsZeroOrOneRow(TARGET))
        .contains("0 行", "1 行");
  }

  @Test
  void checkConstraintRejectsNonPositiveDefault() throws Exception {
    assertThat(QuotaDialectGateScenarios.checkConstraintRejectsNonPositiveDefault(TARGET))
        .contains("SQLState=23513");
  }

  @Test
  void uniqueConflictOnUsageKeyPropagates() throws Exception {
    assertThat(QuotaDialectGateScenarios.uniqueConflictOnUsageKeyPropagates(TARGET))
        .contains("SQLState=23");
  }

  @Test
  void fixedLockOrderCompletesForTwoConnections() throws Exception {
    assertThat(QuotaDialectGateScenarios.fixedLockOrderCompletesForTwoConnections(TARGET))
        .contains("used_rows=25");
  }

  @Test
  void reverseLockOrderYieldsLockFailureAndRollback() throws Exception {
    assertThat(QuotaDialectGateScenarios.reverseLockOrderYieldsLockFailureAndRollback(TARGET))
        .contains("反向锁序");
  }
}
