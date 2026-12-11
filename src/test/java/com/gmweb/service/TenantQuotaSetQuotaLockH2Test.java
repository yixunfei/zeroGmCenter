package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import com.gmweb.model.Tenant;
import com.gmweb.model.TenantQuota;
import com.gmweb.repo.TenantQuotaRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.security.TenantContext;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;

/**
 * 疑问（QUOTA-GOVERNANCE QG-2，设计 R2 §5、§6）：管理员 {@code setQuota} 是否在真实 H2 事务内
 * 先锁当前 tenants 行、再读/写 tenant_quotas，并且失败路径不留下 quota/audit 写入？
 *
 * <p>证据类型：真实 H2（Flyway 迁移后的 tenants/tenant_quotas/dataset_export_usage/audit_logs）
 * 上的行为与回滚证据；锁的调用次序与租户 ID 由 {@code TenantAdminSetQuotaLockOrderTest} 的窄范围
 * 交互证据证明。本类**不**证明跨连接互斥、MySQL 方言、死锁或混跑，这些属于 QG-3。
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:quota-governance-qg2;MODE=MySQL;DB_CLOSE_DELAY=-1",
      "app.auth.rate-limit=1000",
      "app.data-platform.worker.enabled=false",
      "app.data-platform.export.max-rows=500",
      "app.data-platform.export.daily-rows=600",
      "app.data-platform.export.max-bytes=4096",
      "app.platform.query.approval-approved-ttl-seconds=3600"
    })
class TenantQuotaSetQuotaLockH2Test {
  private static final long SEED = 1_000_000L;
  private static final String KEY = "export_rows_per_day";
  private static final String ACTOR = "qg2-h2-actor";

  @Autowired TenantAdminService admin;
  @Autowired TenantRowLock tenantLock;
  @Autowired DailyExportQuota exportQuota;
  @Autowired TenantQuotaRepository quotaRows;
  @Autowired TenantRepository tenants;
  @Autowired JdbcTemplate jdbc;
  @SpyBean AuditService audit;

  private long tenant;
  private String today;

  @BeforeEach
  void setUp() {
    jdbc.update("delete from tenant_quotas");
    jdbc.update("delete from dataset_export_usage");
    jdbc.update("update platform_export_settings set daily_default_rows=? where id=1", SEED);
    Tenant row = new Tenant();
    row.setTenantKey("qg2-lock-" + UUID.randomUUID());
    row.setName("QG-2 setQuota lock");
    tenant = tenants.saveAndFlush(row).getId();
    today = DailyExportQuota.today();
  }

  /** 正例：当前租户改额成功，quota 行与唯一一条审计在同一事务提交。 */
  @Test
  void setQuotaCommitsTheQuotaRowAndOneAuditForTheCurrentTenant() {
    TenantQuota saved = setQuota(KEY, 100, true);

    assertThat(saved.getId()).isNotNull();
    TenantQuota row = quotaRow(KEY).orElseThrow();
    assertThat(row.getTenantId()).isEqualTo(tenant);
    assertThat(row.getLimitValue()).isEqualTo(100);
    assertThat(row.isEnforced()).isTrue();
    assertThat(auditCount()).isEqualTo(1);
    assertThat(auditActions()).containsExactly("QUOTA_UPDATED");
    verify(audit).record(ACTOR, "QUOTA_UPDATED", KEY, "limit=100,enforced=true");
  }

  /** 反例：负数 limit 在任何写入之前被拒绝，quota/audit 均无副作用。 */
  @Test
  void negativeLimitLeavesNoQuotaRowAndNoAudit() {
    assertThatThrownBy(() -> setQuota(KEY, -1, true))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Quota limit cannot be negative");

    assertThat(quotaRow(KEY)).isEmpty();
    assertThat(auditCount()).isZero();
  }

  /** 反例（M1）：limit 低于今日真源用量 → 拒绝，不建/不改行、不写审计、账本不变。 */
  @Test
  void limitBelowTodaysLedgerUsageWritesNothing() {
    exportQuota.reserve(tenant, today, 100);

    assertThatThrownBy(() -> setQuota(KEY, 50, true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Quota limit is below current usage");

    assertThat(quotaRow(KEY)).isEmpty();
    assertThat(auditCount()).isZero();
    assertThat(usedOn(today)).isEqualTo(100);
  }

  /** 反例：租户行不存在时在锁处失败关闭，消息稳定且不含 SQL，quota/audit 无写入。 */
  @Test
  void missingTenantFailsClosedAtTheTenantLock() {
    jdbc.update("delete from tenants where id=?", tenant);

    assertThatThrownBy(() -> setQuota(KEY, 100, true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("当前租户不存在")
        .hasMessageNotContaining("select");

    assertThat(quotaRowCount()).isZero();
    assertThat(auditCount()).isZero();
  }

  /** 非导出 key 保持既有 used_value 语义：不看账本，limit < used 拒绝，limit == used 允许。 */
  @Test
  void nonExportKeysKeepUsedValueSemantics() {
    setQuota("members", 5, true);
    jdbc.update(
        "update tenant_quotas set used_value=3 where tenant_id=? and quota_key=?", tenant, "members");

    assertThatThrownBy(() -> setQuota("members", 2, true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Quota limit is below current usage");
    assertThat(quotaRow("members").orElseThrow().getLimitValue()).isEqualTo(5);
    assertThat(quotaRow("members").orElseThrow().getUsedValue()).isEqualTo(3);
    assertThat(auditCount()).isEqualTo(1);

    setQuota("members", 3, true);
    assertThat(quotaRow("members").orElseThrow().getLimitValue()).isEqualTo(3);
    assertThat(auditCount()).isEqualTo(2);
  }

  /** 反例：审计写入失败时本次 quota 写入整体回滚（同一 REQUIRED 事务）。 */
  @Test
  void auditFailureRollsBackTheQuotaWrite() {
    doThrow(new IllegalStateException("audit unavailable"))
        .when(audit)
        .record(ACTOR, "QUOTA_UPDATED", KEY, "limit=100,enforced=true");

    assertThatThrownBy(() -> setQuota(KEY, 100, true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("audit unavailable");

    // 审计调用发生在 quotas.save 之后（源码线性次序）：调用已到达即证明 save 已执行，行缺失只能是回滚。
    verify(audit).record(ACTOR, "QUOTA_UPDATED", KEY, "limit=100,enforced=true");
    assertThat(quotaRow(KEY)).isEmpty();
    assertThat(quotaRowCount()).isZero();
    assertThat(auditCount()).isZero();
  }

  /** 锁只在调用方事务内可用：无事务直调必须失败，而不是在 autocommit 下取得瞬时锁。 */
  @Test
  void theLockRequiresTheCallersTransaction() {
    assertThatThrownBy(() -> tenantLock.lock(tenant))
        .isInstanceOf(IllegalTransactionStateException.class);
  }

  /** M9（串行部分）：重复改额更新同一行，每次一条审计，不产生重复行。 */
  @Test
  void repeatedSetQuotaUpdatesOneRowAndAuditsEachChange() {
    setQuota(KEY, 300, true);
    setQuota(KEY, 200, true);

    assertThat(quotaRowCount()).isEqualTo(1);
    assertThat(quotaRow(KEY).orElseThrow().getLimitValue()).isEqualTo(200);
    assertThat(auditCount()).isEqualTo(2);
  }

  /** setQuota 不读取平台默认额度行：设置行缺失时改额仍成功（D 只由 reserve 使用）。 */
  @Test
  void setQuotaDoesNotReadThePlatformDefaultRow() {
    jdbc.update("delete from platform_export_settings");
    try {
      setQuota(KEY, 100, true);
      assertThat(quotaRow(KEY)).isPresent();
      assertThat(auditCount()).isEqualTo(1);
    } finally {
      restoreSettingsRow();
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

  private long quotaRowCount() {
    return jdbc.queryForObject(
        "select count(*) from tenant_quotas where tenant_id=?", Long.class, tenant);
  }

  private long auditCount() {
    return jdbc.queryForObject(
        "select count(*) from audit_logs where tenant_id=? and action='QUOTA_UPDATED'",
        Long.class,
        tenant);
  }

  private java.util.List<String> auditActions() {
    return jdbc.queryForList(
        "select action from audit_logs where tenant_id=? order by id", String.class, tenant);
  }

  private long usedOn(String quotaDay) {
    return jdbc.queryForObject(
        "select coalesce(sum(used_rows),0) from dataset_export_usage"
            + " where tenant_id=? and usage_day=?",
        Long.class,
        tenant,
        quotaDay);
  }

  private void restoreSettingsRow() {
    jdbc.update(
        "insert into platform_export_settings"
            + "(id, daily_default_rows, version, updated_at, updated_by)"
            + " values(1,?,1,current_timestamp,'test-restore')",
        SEED);
  }
}
