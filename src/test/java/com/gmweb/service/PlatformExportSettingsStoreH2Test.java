package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.service.PlatformExportSettingsException.Reason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 疑问（QUOTA-GOVERNANCE QG-0，设计 R2 §4.2/§4.5/§5 边 D）：设置单例表、history 协议与 store 的
 * 锁定读/受控写是否按设计成立？
 *
 * <p>证据类型：真实 H2 + Flyway V53。写入用例全部包在回滚事务内，避免测试间互相污染；行的 seed 值由
 * 迁移提供，删除行后按同一 seed 精确恢复，因此"迁移 seed"断言不依赖执行顺序。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:platform-export-settings-store;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000",
    "app.data-platform.worker.enabled=false",
    "app.platform.query.approval-approved-ttl-seconds=3600"})
class PlatformExportSettingsStoreH2Test {
  private static final long SEED = 1_000_000L;

  @Autowired PlatformExportSettingsStore store;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager txManager;

  private TransactionTemplate transactions;

  @BeforeEach
  void ensureSeedRow() {
    transactions = new TransactionTemplate(txManager);
    Integer rows = jdbc.queryForObject("select count(*) from platform_export_settings", Integer.class);
    if (rows == null || rows == 0) insertSeedRow();
  }

  @Test
  void migrationSeedsTheSingleRowAndNoHistory() {
    assertThat(rowCount()).isEqualTo(1);
    assertThat(dailyDefaultRows()).isEqualTo(SEED);
    assertThat(version()).isEqualTo(1L);
    assertThat(jdbc.queryForObject("select updated_by from platform_export_settings where id=1", String.class))
        .isEqualTo("migration-seed");
    assertThat(historyRows()).isZero();
  }

  @Test
  void singletonConstraintRejectsAnotherId() {
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "insert into platform_export_settings"
                        + "(id, daily_default_rows, version, updated_at, updated_by)"
                        + " values(2,100,1,current_timestamp,'probe')"))
        .isInstanceOf(DataAccessException.class);
    assertThat(rowCount()).isEqualTo(1);
  }

  @Test
  void historyCarriesNoForeignKeyToSettingsOrTenants() {
    // 若存在指向设置行/租户的外键，插入不存在的 settings_id 会失败（R2 §5 边 D 要求无反向锁边）。
    assertThatCode(
            () ->
                transactions.executeWithoutResult(
                    status -> {
                      jdbc.update(
                          "insert into platform_export_settings_history"
                              + "(settings_id, old_daily_default_rows, new_daily_default_rows,"
                              + " version, updated_by, updated_at, note)"
                              + " values(999,1,2,1,'probe',current_timestamp,'no-fk')");
                      status.setRollbackOnly();
                    }))
        .doesNotThrowAnyException();
    assertThat(historyRows()).isZero();
  }

  @Test
  void lockedReadRequiresAnExistingTransaction() {
    assertThatThrownBy(() -> store.lockedDailyDefaultRows())
        .isInstanceOf(IllegalTransactionStateException.class);
  }

  @Test
  void lockedReadReturnsTheSeededDefaultInsideATransaction() {
    Long value = transactions.execute(status -> store.lockedDailyDefaultRows());

    assertThat(value).isEqualTo(SEED);
  }

  @Test
  void updateWritesValueAndAppendsHistoryAtomically() {
    transactions.executeWithoutResult(
        status -> {
          PlatformExportSettingsStore.Settings updated =
              store.updateDailyDefaultRows(5_000L, " ops-review ", " ticket-1 ");
          assertThat(updated).isEqualTo(new PlatformExportSettingsStore.Settings(5_000L, 2L));
          assertThat(dailyDefaultRows()).isEqualTo(5_000L);
          assertThat(version()).isEqualTo(2L);
          assertThat(
                  jdbc.queryForObject(
                      "select updated_by from platform_export_settings where id=1", String.class))
              .isEqualTo("ops-review");

          assertThat(historyRows()).isEqualTo(1);
          assertThat(
                  jdbc.queryForObject(
                      "select old_daily_default_rows from platform_export_settings_history",
                      Long.class))
              .isEqualTo(SEED);
          assertThat(
                  jdbc.queryForObject(
                      "select new_daily_default_rows from platform_export_settings_history",
                      Long.class))
              .isEqualTo(5_000L);
          assertThat(
                  jdbc.queryForObject(
                      "select version from platform_export_settings_history", Long.class))
              .isEqualTo(2L);
          assertThat(
                  jdbc.queryForObject(
                      "select note from platform_export_settings_history", String.class))
              .isEqualTo("ticket-1");
          status.setRollbackOnly();
        });

    assertThat(dailyDefaultRows()).isEqualTo(SEED);
    assertThat(historyRows()).isZero();
  }

  @Test
  void updateRejectsInvalidInputWithoutTouchingTheRow() {
    assertInvalidWrite(0L, "ops", null);
    assertInvalidWrite(-5L, "ops", null);
    assertInvalidWrite(5_000L, "  ", null);
    assertInvalidWrite(5_000L, "x".repeat(121), null);
    assertInvalidWrite(5_000L, "ops", "x".repeat(201));

    assertThat(dailyDefaultRows()).isEqualTo(SEED);
    assertThat(version()).isEqualTo(1L);
    assertThat(historyRows()).isZero();
  }

  @Test
  void missingRowFailsClosedForReadAndWrite() {
    jdbc.update("delete from platform_export_settings");
    try {
      assertThatThrownBy(() -> transactions.execute(status -> store.lockedDailyDefaultRows()))
          .isInstanceOf(PlatformExportSettingsException.class)
          .satisfies(
              error ->
                  assertThat(((PlatformExportSettingsException) error).reason())
                      .isEqualTo(Reason.MISSING));
      assertThatThrownBy(() -> store.updateDailyDefaultRows(5_000L, "ops", null))
          .isInstanceOf(PlatformExportSettingsException.class)
          .satisfies(
              error ->
                  assertThat(((PlatformExportSettingsException) error).reason())
                      .isEqualTo(Reason.MISSING));
      assertThat(historyRows()).isZero();
    } finally {
      insertSeedRow();
    }
  }

  private void assertInvalidWrite(long rows, String operator, String note) {
    assertThatThrownBy(() -> store.updateDailyDefaultRows(rows, operator, note))
        .isInstanceOf(PlatformExportSettingsException.class)
        .satisfies(
            error ->
                assertThat(((PlatformExportSettingsException) error).reason())
                    .isEqualTo(Reason.INVALID));
  }

  private void insertSeedRow() {
    jdbc.update(
        "insert into platform_export_settings"
            + "(id, daily_default_rows, version, updated_at, updated_by)"
            + " values(1,?,1,current_timestamp,'migration-seed')",
        SEED);
  }

  private int rowCount() {
    return jdbc.queryForObject("select count(*) from platform_export_settings", Integer.class);
  }

  private long dailyDefaultRows() {
    return jdbc.queryForObject(
        "select daily_default_rows from platform_export_settings where id=1", Long.class);
  }

  private long version() {
    return jdbc.queryForObject(
        "select version from platform_export_settings where id=1", Long.class);
  }

  private int historyRows() {
    return jdbc.queryForObject(
        "select count(*) from platform_export_settings_history", Integer.class);
  }
}
