package com.gmweb.service;

import com.gmweb.repo.TenantQuotaRepository;
import java.time.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Shared UTC-day ledger for dataset streams and preset exports; failed reservations refund their
 * original day.
 *
 * <p>平台默认日额度 D 不再是实例字段：每次 reserve 在租户行锁之后、同一事务内从
 * {@code platform_export_settings} 单行锁定读取（QUOTA-GOVERNANCE R2 §4.2–§4.5）。
 */
@Service
public class DailyExportQuota {
  private static final String KEY = "export_rows_per_day";
  private final TenantQuotaRepository quotas;
  private final JdbcTemplate jdbc;
  private final PlatformExportSettingsStore settings;

  public DailyExportQuota(
      TenantQuotaRepository quotas,
      JdbcTemplate jdbc,
      PlatformExportSettingsStore settings) {
    this.quotas = quotas;
    this.jdbc = jdbc;
    this.settings = settings;
  }

  public static String today() {
    return LocalDate.now(ZoneOffset.UTC).toString();
  }

  @Transactional
  public void reserve(long tenant, String day, long rows) {
    if (rows <= 0) return;
    lock(tenant);
    // 锁序 tenants → platform_export_settings → tenant_quotas/dataset_export_usage（R2 §4.3）。
    long defaultLimit = settings.lockedDailyDefaultRows();
    long limit =
        quotas
            .findByTenantIdAndQuotaKey(tenant, KEY)
            .filter(quota -> quota.isEnforced())
            .map(quota -> Math.min(quota.getLimitValue(), defaultLimit))
            .orElse(defaultLimit);
    if (jdbc.queryForObject(
            "select count(*) from dataset_export_usage where tenant_id=? and usage_day=?",
            Long.class,
            tenant,
            day)
        == 0)
      jdbc.update(
          "insert into dataset_export_usage(tenant_id,usage_day,used_rows) values(?,?,0)",
          tenant,
          day);
    if (rows > limit
        || jdbc.update(
                "update dataset_export_usage set used_rows=used_rows+? where tenant_id=? and"
                    + " usage_day=? and used_rows<=?",
                rows,
                tenant,
                day,
                limit - rows)
            != 1) throw new IllegalStateException("今日企业导出额度已用完");
    synchronizeDisplay(tenant);
  }

  @Transactional
  public void release(long tenant, String day, long rows) {
    if (rows <= 0) return;
    lock(tenant);
    if (jdbc.update(
            "update dataset_export_usage set used_rows=used_rows-? where tenant_id=? and"
                + " usage_day=? and used_rows>=?",
            rows,
            tenant,
            day,
            rows)
        != 1) throw new IllegalStateException("导出额度回收失败");
    synchronizeDisplay(tenant);
  }

  private void lock(long tenant) {
    jdbc.queryForObject("select id from tenants where id=? for update", Long.class, tenant);
  }

  private void synchronizeDisplay(long tenant) {
    long used = quotas.exportUsage(tenant, today());
    jdbc.update(
        "update tenant_quotas set used_value=?,updated_at=? where tenant_id=? and quota_key=?",
        used,
        java.sql.Timestamp.from(Instant.now()),
        tenant,
        KEY);
  }
}
