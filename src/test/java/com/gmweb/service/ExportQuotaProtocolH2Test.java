package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.model.Tenant;
import com.gmweb.model.TenantQuota;
import com.gmweb.repo.TenantQuotaRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.security.TenantContext;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 疑问（QUOTA-GOVERNANCE QG-1，设计 R2 §4.4–§4.6、§6、§8）：改额矩阵 M1–M6/M8–M10/M15 与
 * R6/R7 Long 边界在纯领域层是否成立？有效额度是否始终是 {@code min(limit_value, D)}（或 D），
 * 已提交用量不被追溯，极大请求不会因算术溢出被放行？
 *
 * <p>反例口径：本上下文把遗留键 {@code app.data-platform.export.daily-rows} 设为 5，低于所有成功用例；
 * 任何仍按实例配置裁决的实现都会在 {@code reserve(>=6)} 处失败。证据类型：真实 H2（Flyway 迁移后的
 * 设置表 + 账本表）+ {@link DailyExportQuota}/{@link TenantAdminService} 实跑。
 *
 * <p>不在本卡范围：M7/M11–M14 的真正并发、设置写互斥与混跑门禁（QG-2/QG-3）；本类不伪造跨线程或
 * 跨数据库证明，M9 只覆盖串行“首次建行/后续更新”。
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:quota-governance-qg1;MODE=MySQL;DB_CLOSE_DELAY=-1",
      "app.auth.rate-limit=1000",
      "app.data-platform.worker.enabled=false",
      "app.data-platform.export.max-rows=5",
      "app.data-platform.export.daily-rows=5",
      "app.data-platform.export.max-bytes=1024",
      "app.platform.query.approval-approved-ttl-seconds=3600"
    })
class ExportQuotaProtocolH2Test {
  private static final long SEED = 1_000_000L;
  private static final String KEY = "export_rows_per_day";
  private static final String ACTOR = "qg1-tester";

  @Autowired DailyExportQuota quota;
  @Autowired PlatformExportSettingsStore settings;
  @Autowired TenantAdminService admin;
  @Autowired TenantQuotaRepository quotaRows;
  @Autowired TenantRepository tenants;
  @Autowired JdbcTemplate jdbc;

  private long tenant;
  private String day;
  private String yesterday;

  @BeforeEach
  void setUp() {
    jdbc.update("delete from dataset_export_usage");
    jdbc.update("delete from tenant_quotas");
    jdbc.update("update platform_export_settings set daily_default_rows=? where id=1", SEED);
    Tenant row = new Tenant();
    row.setTenantKey("qg1-protocol-" + UUID.randomUUID());
    row.setName("QG-1 protocol");
    tenant = tenants.saveAndFlush(row).getId();
    day = DailyExportQuota.today();
    yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString();
  }

  // ------------------------------------------------------------------ M1–M6 / M8–M10 / M15

  /** M1：新 limit 低于今日用量 → 拒绝，且不建/不改 quota 行、账本不变。 */
  @Test
  void limitBelowCurrentUsageIsRejectedAndWritesNothing() {
    quota.reserve(tenant, day, 100);

    assertThatThrownBy(() -> setQuota(KEY, 50, true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("below current usage");

    assertThat(quotaRow(KEY)).isEmpty();
    assertThat(usedOn(day)).isEqualTo(100);
  }

  /** M2：limit == 今日用量 → 允许改额；此后正增量被拒，release 不受影响。 */
  @Test
  void limitEqualToUsageFreezesNewReservesButNotReleases() {
    quota.reserve(tenant, day, 100);
    setQuota(KEY, 100, true);

    assertThatThrownBy(() -> quota.reserve(tenant, day, 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");
    assertThat(usedOn(day)).isEqualTo(100);

    quota.release(tenant, day, 100);
    assertThat(usedOn(day)).isZero();

    quota.reserve(tenant, day, 1);
    assertThat(usedOn(day)).isEqualTo(1);
  }

  /** M3：limit > 今日用量 → 可用空间 = min(limit, D) - 今日用量。 */
  @Test
  void limitAboveUsageCapsReserveAtTheTenantLimit() {
    quota.reserve(tenant, day, 100);
    setQuota(KEY, 200, true);

    quota.reserve(tenant, day, 100);
    assertThat(usedOn(day)).isEqualTo(200);

    assertThatThrownBy(() -> quota.reserve(tenant, day, 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");
    assertThat(usedOn(day)).isEqualTo(200);
  }

  /** M4：先降后升各次独立线性化；已拒绝的增量不追溯补偿。 */
  @Test
  void raisingTheLimitLaterDoesNotRetroactivelyCompensate() {
    quota.reserve(tenant, day, 100);
    setQuota(KEY, 100, true);
    assertThatThrownBy(() -> quota.reserve(tenant, day, 50))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");

    setQuota(KEY, 300, true);
    quota.reserve(tenant, day, 50);

    assertThat(usedOn(day)).isEqualTo(150);
  }

  /** M5：enforced true→false → 有效限额回到 D；在途用量不追溯。 */
  @Test
  void disablingEnforcementFallsBackToTheDatabaseDefault() {
    setQuota(KEY, 100, true);
    quota.reserve(tenant, day, 100);
    assertThatThrownBy(() -> quota.reserve(tenant, day, 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");

    setQuota(KEY, 100, false);
    quota.reserve(tenant, day, 150);

    assertThat(usedOn(day)).isEqualTo(250);
  }

  /**
   * M6 + M8 + M15：D 已降到低于今日用量后再把 enforced 打开 → 有效限额 = min(limit, D) < 用量，
   * 后续 reserve 全部拒绝，已提交用量不退，quota 行 limit_value 不被改写。
   */
  @Test
  void enablingEnforcementAfterDefaultDropRejectsEverythingWithoutRefundingUsage() {
    setQuota(KEY, 1_000, false);
    quota.reserve(tenant, day, 150);
    settings.updateDailyDefaultRows(100, ACTOR, "M6/M8 drop");

    assertThatThrownBy(() -> quota.reserve(tenant, day, 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");

    setQuota(KEY, 1_000, true);
    assertThatThrownBy(() -> quota.reserve(tenant, day, 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");

    assertThat(usedOn(day)).isEqualTo(150);
    assertThat(quotaRow(KEY).orElseThrow().getLimitValue()).isEqualTo(1_000);
  }

  /** M8：D 调小到低于今日用量 → 后续拒绝、已提交用量不退；新的一天仍按新 D 裁决。 */
  @Test
  void defaultDropBelowUsageRejectsNewReservesWithoutTouchingCommittedRows() {
    quota.reserve(tenant, day, 400);
    settings.updateDailyDefaultRows(100, ACTOR, "M8 drop");

    assertThatThrownBy(() -> quota.reserve(tenant, day, 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");
    assertThat(usedOn(day)).isEqualTo(400);

    quota.reserve(tenant, yesterday, 60);
    assertThat(usedOn(yesterday)).isEqualTo(60);
  }

  /** M15：D 低于租户 limit_value → 有效额度 = D，limit_value 本身不产生写入。 */
  @Test
  void databaseDefaultBelowTenantLimitCapsWithoutWritingTheQuotaRow() {
    setQuota(KEY, 500, true);
    settings.updateDailyDefaultRows(100, ACTOR, "M15 cap");

    quota.reserve(tenant, day, 100);
    assertThatThrownBy(() -> quota.reserve(tenant, day, 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");

    assertThat(usedOn(day)).isEqualTo(100);
    assertThat(quotaRow(KEY).orElseThrow().getLimitValue()).isEqualTo(500);
    assertThat(quotaRows.count()).isEqualTo(1);
  }

  /** M9（串行部分）：quota 行不存在时首次改额建行，后续改额更新同一行，不产生重复行。 */
  @Test
  void firstQuotaWriteCreatesOneRowAndLaterWritesUpdateIt() {
    setQuota(KEY, 300, true);
    setQuota(KEY, 200, true);

    assertThat(quotaRows.count()).isEqualTo(1);
    assertThat(quotaRow(KEY).orElseThrow().getLimitValue()).isEqualTo(200);
  }

  /** M10：负数 limit 在 Java 层拒绝，且不留下 quota 行。 */
  @Test
  void negativeLimitIsRejectedWithoutCreatingARow() {
    assertThatThrownBy(() -> setQuota(KEY, -1, true))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("negative");

    assertThat(quotaRow(KEY)).isEmpty();
  }

  /** R9：未知 quota key 走既有通用能力，不影响导出账本与有效额度。 */
  @Test
  void unknownQuotaKeyDoesNotAffectTheExportLedger() {
    setQuota("members", 5, true);

    quota.reserve(tenant, day, 400);

    assertThat(usedOn(day)).isEqualTo(400);
    assertThat(quotaRow("members").orElseThrow().getLimitValue()).isEqualTo(5);
  }

  // ------------------------------------------------------------------------- R6 / R7 Long

  /** R6 正例：D=Long.MAX_VALUE 时 reserve(MAX) 成功；随后 reserve(1) 拒绝；release(MAX) 归零。 */
  @Test
  void longMaxValueDefaultAllowsExactlyOneMaxReserveThenRefundsIt() {
    settings.updateDailyDefaultRows(Long.MAX_VALUE, ACTOR, "R6 max default");

    quota.reserve(tenant, day, Long.MAX_VALUE);
    assertThat(usedOn(day)).isEqualTo(Long.MAX_VALUE);

    assertThatThrownBy(() -> quota.reserve(tenant, day, 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");
    assertThat(usedOn(day)).isEqualTo(Long.MAX_VALUE);

    quota.release(tenant, day, Long.MAX_VALUE);
    assertThat(usedOn(day)).isZero();
  }

  /** R7：极大请求在 rows > effective 前置拒绝，不进入 SQL；账本无行、无部分写入。 */
  @Test
  void oversizedRequestIsRejectedBeforeAnyLedgerWrite() {
    settings.updateDailyDefaultRows(100, ACTOR, "R7 oversized");
    assertThatThrownBy(() -> quota.reserve(tenant, day, Long.MAX_VALUE))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");
    assertThat(usageRows()).isZero();

    settings.updateDailyDefaultRows(Long.MAX_VALUE - 1, ACTOR, "R7 near max");
    assertThatThrownBy(() -> quota.reserve(tenant, day, Long.MAX_VALUE))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");
    assertThat(usageRows()).isZero();
  }

  /** R2/R6：release 不能把 used_rows 减成负数（条件 UPDATE 拒绝超额回收）。 */
  @Test
  void releaseCannotDriveUsageNegative() {
    quota.reserve(tenant, day, 100);

    assertThatThrownBy(() -> quota.release(tenant, day, 101))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("回收");

    assertThat(usedOn(day)).isEqualTo(100);
  }

  /** R6：rows <= 0 早退——早于设置行读取与任何账本写入（此处设置行已删除仍成功）。 */
  @Test
  void nonPositiveRequestsShortCircuitBeforeSettingsAndLedger() {
    jdbc.update("delete from platform_export_settings");
    try {
      quota.reserve(tenant, day, 0);
      quota.reserve(tenant, day, -5);
      quota.release(tenant, day, 0);
      quota.release(tenant, day, -5);

      assertThat(usageRows()).isZero();
    } finally {
      restoreSeedRow();
    }
  }

  // ------------------------------------------------------------------------------ helpers

  private TenantQuota setQuota(String key, long limit, boolean enforced) {
    TenantContext.set(tenant);
    try {
      return admin.setQuota(key, limit, enforced, ACTOR);
    } finally {
      TenantContext.clear();
    }
  }

  private Optional<TenantQuota> quotaRow(String key) {
    return quotaRows.findByTenantIdAndQuotaKey(tenant, key);
  }

  private long usedOn(String quotaDay) {
    return jdbc.queryForObject(
        "select coalesce(sum(used_rows),0) from dataset_export_usage"
            + " where tenant_id=? and usage_day=?",
        Long.class,
        tenant,
        quotaDay);
  }

  private long usageRows() {
    return jdbc.queryForObject(
        "select count(*) from dataset_export_usage where tenant_id=?", Long.class, tenant);
  }

  private void restoreSeedRow() {
    jdbc.update(
        "insert into platform_export_settings"
            + "(id, daily_default_rows, version, updated_at, updated_by)"
            + " values(1,?,1,current_timestamp,'test-restore')",
        SEED);
  }
}
