package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.model.Tenant;
import com.gmweb.model.TenantQuota;
import com.gmweb.repo.TenantQuotaRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.service.DailyExportQuota;
import com.gmweb.service.ExportQuotaService;
import com.gmweb.service.TenantAdminService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 疑问（QUOTA-GOVERNANCE QG-1，设计 R2 §7.1–§7.3、§8）：跨日矩阵 X1–X7/X9–X11 的退款、恢复与
 * 重复关闭不变量，以及 X8（历史行 {@code quotaDay == null}）是否在任何账本写入之前失败关闭？
 *
 * <p>反例口径：任务行由测试直接写成 RUNNING 并显式给出冻结记账日与已计增量，因此“进度发生在昨天、
 * 失败/取消/恢复发生在今天”的跨日时序无需等待真实日界线。证据类型：真实 H2 账本表 +
 * {@link DatasetJobStore}/{@link DailyExportQuota} 实跑，单线程串行；跨线程竞态留给 QG-3。
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:quota-governance-qg1-crossday;MODE=MySQL;DB_CLOSE_DELAY=-1",
      "app.auth.rate-limit=1000",
      "app.data-platform.worker.enabled=false",
      "app.data-platform.export.max-rows=500",
      "app.data-platform.export.daily-rows=600",
      "app.data-platform.export.max-bytes=4096",
      "app.platform.query.approval-approved-ttl-seconds=3600"
    })
class DatasetQuotaCrossDayH2Test {
  private static final String KEY = "export_rows_per_day";
  private static final String OWNER = "qg1-owner";

  @Autowired DatasetJobStore store;
  @Autowired DatasetJobRepository jobs;
  @Autowired DailyExportQuota quota;
  @Autowired ExportQuotaService presetQuota;
  @Autowired TenantAdminService admin;
  @Autowired TenantQuotaRepository quotaRows;
  @Autowired TenantRepository tenants;
  @Autowired JdbcTemplate jdbc;

  private long tenant;
  private String today;
  private String yesterday;

  @BeforeEach
  void setUp() {
    jobs.deleteAll();
    jdbc.update("delete from dataset_export_usage");
    jdbc.update("delete from tenant_quotas");
    jdbc.update("update platform_export_settings set daily_default_rows=1000000 where id=1");
    Tenant row = new Tenant();
    row.setTenantKey("qg1-crossday-" + UUID.randomUUID());
    row.setName("QG-1 cross day");
    tenant = tenants.saveAndFlush(row).getId();
    today = DailyExportQuota.today();
    yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString();
  }

  /** X1：日 A 进度、日 B 失败 → 退款回 A，B 账本不动，显示副本刷新为 B（今日）值。 */
  @Test
  void failureOnALaterDayRefundsTheFrozenDayOnly() {
    quota.reserve(tenant, yesterday, 12);
    // 显示副本先停在“昨天已计 12”的状态；退款后它必须刷新为今日值，而不是把退款当成今日用量。
    seedDisplayRow(12);
    DatasetJob job = running(yesterday, 12);

    store.fail(job.getId(), job.getLeaseToken(), "boom");

    assertThat(usedOn(yesterday)).isZero();
    assertThat(usedOn(today)).isZero();
    assertThat(usageRows()).isEqualTo(1);
    assertThat(displayUsed()).isZero();
    DatasetJob failed = jobs.findById(job.getId()).orElseThrow();
    assertThat(failed.getStatus()).isEqualTo("FAILED");
    assertThat(failed.getRowCount()).isZero();
    assertThat(failed.getQuotaDay()).isEqualTo(yesterday);
  }

  /** X2：日 A 进度、日 B 取消 → 同 X1。 */
  @Test
  void cancellationOnALaterDayRefundsTheFrozenDayOnly() {
    quota.reserve(tenant, yesterday, 12);
    DatasetJob job = running(yesterday, 12);

    store.cancel(job.getId(), tenant, OWNER);

    assertThat(usedOn(yesterday)).isZero();
    assertThat(usedOn(today)).isZero();
    assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo("CANCELLED");
  }

  /** X3：日 A 进度、日 B 租约恢复 → 先退 A，新尝试 quotaDay=B，新进度记 B。 */
  @Test
  void leaseRecoveryRefundsTheOldDayThenBooksTheNewDay() {
    quota.reserve(tenant, yesterday, 12);
    DatasetJob job = running(yesterday, 12);
    expireLease(job);

    DatasetJob second = store.claim(job.getId());

    assertThat(second).isNotNull();
    assertThat(second.getAttempts()).isEqualTo(2);
    assertThat(second.getQuotaDay()).isEqualTo(today);
    assertThat(usedOn(yesterday)).isZero();

    store.progress(job.getId(), second.getLeaseToken(), 5, 10);
    assertThat(usedOn(today)).isEqualTo(5);
    assertThat(usedOn(yesterday)).isZero();
  }

  /** X4：重复 fail（含错误 token）最多退款一次。 */
  @Test
  void repeatedFailuresRefundAtMostOnce() {
    quota.reserve(tenant, yesterday, 12);
    DatasetJob job = running(yesterday, 12);

    assertThat(store.fail(job.getId(), "stale-token", "wrong token")).isFalse();
    assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo("RUNNING");
    assertThat(usedOn(yesterday)).isEqualTo(12);

    assertThat(store.fail(job.getId(), job.getLeaseToken(), "first")).isTrue();
    assertThat(store.fail(job.getId(), job.getLeaseToken(), "second")).isFalse();

    assertThat(usedOn(yesterday)).isZero();
    assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo("FAILED");
  }

  /** X5：记账日由任务行冻结，与调用时刻无关——今天调用仍记入昨天的 quotaDay。 */
  @Test
  void progressOnTheNextDayStaysOnTheFrozenQuotaDay() {
    quota.reserve(tenant, yesterday, 12);
    DatasetJob job = running(yesterday, 12);

    store.progress(job.getId(), job.getLeaseToken(), 20, 100);

    assertThat(usedOn(yesterday)).isEqualTo(20);
    assertThat(usedOn(today)).isZero();
    assertThat(jobs.findById(job.getId()).orElseThrow().getQuotaDay()).isEqualTo(yesterday);
  }

  /** X6：改额只用今日用量做 M1 判定与后续 reserve，昨日账本（含待退款量）不变。 */
  @Test
  void limitChangesJudgeOnlyTodaysUsage() {
    quota.reserve(tenant, yesterday, 400);
    quota.reserve(tenant, today, 10);

    setQuota(50, true);

    assertThat(quotaRow().getLimitValue()).isEqualTo(50);
    assertThat(usedOn(yesterday)).isEqualTo(400);
    assertThat(usedOn(today)).isEqualTo(10);

    quota.reserve(tenant, today, 40);
    assertThat(usedOn(today)).isEqualTo(50);
    assertThatThrownBy(() -> quota.reserve(tenant, today, 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");
    assertThat(usedOn(yesterday)).isEqualTo(400);
  }

  /** X7（I4）：旧日退款失败 → 整个 claim 回滚（任务保持 RUNNING/旧 token/旧日），恢复账本后可重试。 */
  @Test
  void recoveryRollsBackCompletelyWhenTheOldDayRefundFails() {
    quota.reserve(tenant, yesterday, 12);
    DatasetJob job = running(yesterday, 12);
    expireLease(job);
    String token = job.getLeaseToken();
    jdbc.update(
        "delete from dataset_export_usage where tenant_id=? and usage_day=?", tenant, yesterday);

    assertThatThrownBy(() -> store.claim(job.getId()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("回收");

    DatasetJob unchanged = jobs.findById(job.getId()).orElseThrow();
    assertThat(unchanged.getStatus()).isEqualTo("RUNNING");
    assertThat(unchanged.getLeaseToken()).isEqualTo(token);
    assertThat(unchanged.getQuotaDay()).isEqualTo(yesterday);
    assertThat(unchanged.getAttempts()).isEqualTo(1);
    assertThat(unchanged.getRowCount()).isEqualTo(12);
    assertThat(usageRows()).isZero();

    quota.reserve(tenant, yesterday, 12);
    DatasetJob retried = store.claim(job.getId());

    assertThat(retried).isNotNull();
    assertThat(retried.getQuotaDay()).isEqualTo(today);
    assertThat(usedOn(yesterday)).isZero();
  }

  /** X8：null quotaDay 的 progress 在账本/任务行计数写入前失败关闭；refund 仍短路不回收。 */
  @Test
  void progressFailsClosedWhenTheFrozenQuotaDayIsNull() {
    DatasetJob job = running(null, 0);

    assertThatThrownBy(() -> store.progress(job.getId(), job.getLeaseToken(), 5, 10))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("记账日")
        .hasMessageNotContaining("select")
        .hasMessageNotContaining("insert");
    assertThat(usageRows()).isZero();
    DatasetJob untouched = jobs.findById(job.getId()).orElseThrow();
    assertThat(untouched.getRowCount()).isZero();
    assertThat(untouched.getByteCount()).isZero();
    assertThat(untouched.getQuotaDay()).isNull();

    // 同一不稳定行不允许“零增量时偶然通过”。
    assertThatThrownBy(() -> store.progress(job.getId(), job.getLeaseToken(), 0, 0))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("记账日");

    // 历史 null 行的退款仍短路：不回收不存在的日值，也不建行。
    store.fail(job.getId(), job.getLeaseToken(), "历史行无冻结记账日");
    assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo("FAILED");
    assertThat(usageRows()).isZero();
  }

  /** X9：零增量 progress 允许且无账本写入（仅字节计数推进）。 */
  @Test
  void zeroIncrementProgressWritesNoLedgerRow() {
    DatasetJob job = running(today, 0);

    store.progress(job.getId(), job.getLeaseToken(), 0, 100);

    assertThat(usageRows()).isZero();
    DatasetJob updated = jobs.findById(job.getId()).orElseThrow();
    assertThat(updated.getRowCount()).isZero();
    assertThat(updated.getByteCount()).isEqualTo(100);
  }

  /** X10：旧链 Reservation 重复 close 只 release 一次；已 commit 的 close 不再 release。 */
  @Test
  void repeatedCloseReleasesTheReservationOnlyOnce() {
    TenantContext.set(tenant);
    try {
      ExportQuotaService.Reservation reservation = presetQuota.reserve(50);
      assertThat(usedOn(today)).isEqualTo(50);

      reservation.close();
      assertThat(usedOn(today)).isZero();
      reservation.close();
      assertThat(usedOn(today)).isZero();

      ExportQuotaService.Reservation committed = presetQuota.reserve(30);
      committed.commit();
      committed.close();
      assertThat(usedOn(today)).isEqualTo(30);
    } finally {
      TenantContext.clear();
    }
  }

  /** X11：cancel 与 fail 任意先后顺序都恰好退款一次，终态唯一。 */
  @Test
  void cancelAndFailRefundExactlyOnceInEitherOrder() {
    quota.reserve(tenant, yesterday, 12);
    DatasetJob cancelledFirst = running(yesterday, 12);
    store.cancel(cancelledFirst.getId(), tenant, OWNER);
    store.fail(cancelledFirst.getId(), cancelledFirst.getLeaseToken(), "late fail");
    store.cancel(cancelledFirst.getId(), tenant, OWNER);

    assertThat(jobs.findById(cancelledFirst.getId()).orElseThrow().getStatus())
        .isEqualTo("CANCELLED");
    assertThat(usedOn(yesterday)).isZero();

    quota.reserve(tenant, yesterday, 12);
    DatasetJob failedFirst = running(yesterday, 12);
    store.fail(failedFirst.getId(), failedFirst.getLeaseToken(), "boom");
    store.cancel(failedFirst.getId(), tenant, OWNER);

    assertThat(jobs.findById(failedFirst.getId()).orElseThrow().getStatus()).isEqualTo("FAILED");
    assertThat(usedOn(yesterday)).isZero();
  }

  // ------------------------------------------------------------------------------ helpers

  /** RUNNING 任务行：冻结记账日与已计增量显式给出，模拟跨日/历史行。 */
  private DatasetJob running(String quotaDay, long rowCount) {
    DatasetJob job = new DatasetJob();
    job.setTenantId(tenant);
    job.setGameId(1L);
    job.setOwner(OWNER);
    job.setQuestionId(1L);
    job.setQuestionVersion(0);
    job.setName("QG-1 cross day");
    job.setRequestKey(UUID.randomUUID().toString());
    job.setSpecJson("{}");
    job.setPolicyStamp("qg1-stamp");
    job.setStatus("RUNNING");
    job.setLeaseToken(UUID.randomUUID().toString());
    job.setLeaseUntil(Instant.now().plusSeconds(120));
    job.setAttempts(1);
    job.setRowCount(rowCount);
    job.setByteCount(0);
    job.setQuotaDay(quotaDay);
    job.setQuotaTracked(true);
    job.setAllowedMaxRows(500L);
    job.setAllowedMaxBytes(4096L);
    return jobs.saveAndFlush(job);
  }

  private void expireLease(DatasetJob job) {
    job.setLeaseUntil(Instant.now().minusSeconds(1));
    jobs.saveAndFlush(job);
  }

  private void seedDisplayRow(long usedValue) {
    TenantQuota row = new TenantQuota();
    row.setTenantId(tenant);
    row.setQuotaKey(KEY);
    row.setLimitValue(1_000);
    row.setUsedValue(usedValue);
    row.setEnforced(true);
    quotaRows.saveAndFlush(row);
  }

  private long displayUsed() {
    return jdbc.queryForObject(
        "select used_value from tenant_quotas where tenant_id=? and quota_key=?",
        Long.class,
        tenant,
        KEY);
  }

  private void setQuota(long limit, boolean enforced) {
    TenantContext.set(tenant);
    try {
      admin.setQuota(KEY, limit, enforced, "qg1-tester");
    } finally {
      TenantContext.clear();
    }
  }

  private TenantQuota quotaRow() {
    return quotaRows.findByTenantIdAndQuotaKey(tenant, KEY).orElse(null);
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
}
