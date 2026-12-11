package com.gmweb.queryexecution;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/** V51/V52 审批迁移的 H2（MySQL 兼容模式）执行轮；每场景独立内存库，一次通过即停。 */
class ApprovalFoundationMigrationH2Test {

  private static String h2Url(String scenario) {
    return "jdbc:h2:mem:approval-" + scenario + "-" + UUID.randomUUID()
        + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
  }

  @Test
  void freshMigrateAppliesApprovalColumnsAndIndexes() throws Exception {
    ApprovalMigrationScenarios.freshMigrateAppliesColumnsAndIndexes(
        h2Url("fresh"), "sa", "", "h2");
  }

  @Test
  void queuedStockFailsAndTerminalHistoryMarkedNotRequired() throws Exception {
    ApprovalMigrationScenarios.stockDispositionKeepsAuthorizationFactsNull(
        h2Url("stock"), "sa", "", "h2");
  }

  @Test
  void runningStockAbortsMigrationUntilHandled() throws Exception {
    ApprovalMigrationScenarios.runningStockAbortsMigration(h2Url("gate"), "sa", "", "h2");
  }

  @Test
  void fingerprintConstraintRejectsIllegalValues() throws Exception {
    ApprovalMigrationScenarios.fingerprintConstraintRejectsIllegalValues(h2Url("fp"), "sa", "", "h2");
  }

  @Test
  void summaryColumnIsNullableWithoutIndexOrBackfill() throws Exception {
    ApprovalMigrationScenarios.summaryColumnIsNullableWithoutIndexOrBackfill(
        h2Url("summary"), "sa", "", "h2");
  }
}
