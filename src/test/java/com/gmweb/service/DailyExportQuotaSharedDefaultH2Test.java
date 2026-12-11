package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.model.Tenant;
import com.gmweb.repo.TenantRepository;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 疑问（QUOTA-GOVERNANCE QG-0，设计 R2 §4.2–§4.6）：平台默认日额度 D 是否只来自
 * {@code platform_export_settings} 单行、在 reserve 事务内锁定读，缺失/非正值/读取失败是否失败关闭？
 *
 * <p>反例口径：本上下文把遗留键 {@code app.data-platform.export.daily-rows} 设为 5，低于下面所有
 * 成功用例的请求量。任何仍按实例配置裁决的实现都会在 {@code reserve(400)} 处失败。证据类型：真实 H2
 * （Flyway 迁移后的设置表）+ {@link DailyExportQuota} 实跑，不使用 mock 自证多实例配置。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:quota-shared-default;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000",
    "app.data-platform.worker.enabled=false",
    "app.data-platform.export.max-rows=5",
    "app.data-platform.export.daily-rows=5",
    "app.data-platform.export.max-bytes=1024",
    "app.platform.query.approval-approved-ttl-seconds=3600"})
class DailyExportQuotaSharedDefaultH2Test {
  private static final long SEED = 1_000_000L;

  @Autowired DailyExportQuota quota;
  @Autowired JdbcTemplate jdbc;
  @Autowired TenantRepository tenants;

  private long tenant;
  private String day;

  @BeforeEach
  void setUp() {
    jdbc.update("delete from dataset_export_usage");
    Tenant row = new Tenant();
    row.setTenantKey("qg0-" + UUID.randomUUID());
    row.setName("QG-0 shared default");
    tenant = tenants.saveAndFlush(row).getId();
    day = LocalDate.now(ZoneOffset.UTC).toString();
  }

  @Test
  void legacyInstanceConfigNoLongerAdjudicates() {
    // 遗留键=5；数据库 D 保持 seed 1_000_000，400 行必须放行。
    quota.reserve(tenant, day, 400);

    assertThat(usedRows()).isEqualTo(400);
  }

  @Test
  void databaseDefaultCapsReserveAndRejectsAboveIt() {
    setDefault(700);
    try {
      quota.reserve(tenant, day, 650);
      assertThat(usedRows()).isEqualTo(650);

      assertThatThrownBy(() -> quota.reserve(tenant, day, 51))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("额度");
      assertThat(usedRows()).isEqualTo(650);
    } finally {
      setDefault(SEED);
    }
  }

  @Test
  void committedDefaultChangeAppliesToTheNextReserve() {
    setDefault(700);
    try {
      quota.reserve(tenant, day, 400);
      setDefault(100);

      assertThatThrownBy(() -> quota.reserve(tenant, day, 1))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("额度");
      assertThat(usedRows()).isEqualTo(400);
    } finally {
      setDefault(SEED);
    }
  }

  @Test
  void missingSettingsRowFailsClosedWithoutWritingUsage() {
    jdbc.update("delete from platform_export_settings");
    try {
      assertThatThrownBy(() -> quota.reserve(tenant, day, 10))
          .isNotInstanceOf(IllegalStateException.class)
          .hasMessageContaining("默认额度");
      assertThat(usageRows()).isZero();
    } finally {
      restoreSeedRow();
    }
  }

  @Test
  void nonPositiveSettingsRowFailsClosedWithoutWritingUsage() {
    jdbc.execute("alter table platform_export_settings drop constraint chk_platform_export_daily_positive");
    try {
      jdbc.update("update platform_export_settings set daily_default_rows=0 where id=1");

      assertThatThrownBy(() -> quota.reserve(tenant, day, 1))
          .isNotInstanceOf(IllegalStateException.class)
          .hasMessageContaining("默认额度");
      assertThat(usageRows()).isZero();
    } finally {
      setDefault(SEED);
      jdbc.execute(
          "alter table platform_export_settings add constraint chk_platform_export_daily_positive"
              + " check (daily_default_rows > 0)");
    }
  }

  @Test
  void nullSettingsRowFailsClosedWithoutWritingUsage() {
    jdbc.execute("alter table platform_export_settings drop constraint chk_platform_export_daily_positive");
    jdbc.execute("alter table platform_export_settings alter column daily_default_rows set null");
    try {
      jdbc.update("update platform_export_settings set daily_default_rows=null where id=1");

      assertThatThrownBy(() -> quota.reserve(tenant, day, 1))
          .isNotInstanceOf(IllegalStateException.class)
          .hasMessageContaining("默认额度");
      assertThat(usageRows()).isZero();
    } finally {
      setDefault(SEED);
      jdbc.execute("alter table platform_export_settings alter column daily_default_rows set not null");
      jdbc.execute(
          "alter table platform_export_settings add constraint chk_platform_export_daily_positive"
              + " check (daily_default_rows > 0)");
    }
  }

  @Test
  void lockedReadFailurePropagatesInsteadOfLookingLikeExhaustion() {
    jdbc.execute("alter table platform_export_settings rename to platform_export_settings_probe");
    try {
      assertThatThrownBy(() -> quota.reserve(tenant, day, 10)).isInstanceOf(DataAccessException.class);
      assertThat(usageRows()).isZero();
    } finally {
      jdbc.execute("alter table platform_export_settings_probe rename to platform_export_settings");
    }
  }

  @Test
  void releaseRefundsWithoutReadingTheDefault() {
    quota.reserve(tenant, day, 100);
    jdbc.update("delete from platform_export_settings");
    try {
      quota.release(tenant, day, 100);

      assertThat(usedRows()).isZero();
    } finally {
      restoreSeedRow();
    }
  }

  private void setDefault(long rows) {
    jdbc.update("update platform_export_settings set daily_default_rows=? where id=1", rows);
  }

  private void restoreSeedRow() {
    jdbc.update(
        "insert into platform_export_settings"
            + "(id, daily_default_rows, version, updated_at, updated_by)"
            + " values(1,?,1,current_timestamp,'test-restore')",
        SEED);
  }

  private long usedRows() {
    return jdbc.queryForObject(
        "select used_rows from dataset_export_usage where tenant_id=? and usage_day=?",
        Long.class,
        tenant,
        day);
  }

  private long usageRows() {
    return jdbc.queryForObject(
        "select count(*) from dataset_export_usage where tenant_id=?", Long.class, tenant);
  }
}
