-- H20-EXPORT-APPROVAL-QUOTA-GOVERNANCE-STORE / QG-0（设计 R2 §4.2）：平台默认日额度 D 的唯一真源。
-- 单例行 platform_export_settings(id=1)：租户额度行缺失或 enforced=false 时的日上限，也是 enforced=true 时的封顶值。
-- append-only 变更审计落在 platform_export_settings_history；它**没有外键**，避免 settings → tenants 反向锁边（R2 §5 边 D）。
-- H2/MySQL 双可执行：不引入方言专有语法；CHECK 只作附加保护，Java 读写仍校验 daily_default_rows > 0。
-- seed 1000000 等于旧代码默认值，本迁移不改变任何租户的有效额度（R2 §4.2 门禁）。

CREATE TABLE platform_export_settings (
  id BIGINT NOT NULL PRIMARY KEY,
  daily_default_rows BIGINT NOT NULL,
  version BIGINT NOT NULL,
  updated_at TIMESTAMP NOT NULL,
  updated_by VARCHAR(120) NOT NULL,
  CONSTRAINT chk_platform_export_daily_positive CHECK (daily_default_rows > 0),
  CONSTRAINT chk_platform_export_singleton CHECK (id = 1)
);

INSERT INTO platform_export_settings (id, daily_default_rows, version, updated_at, updated_by)
VALUES (1, 1000000, 1, CURRENT_TIMESTAMP, 'migration-seed');

CREATE TABLE platform_export_settings_history (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  settings_id BIGINT NOT NULL,
  old_daily_default_rows BIGINT NOT NULL,
  new_daily_default_rows BIGINT NOT NULL,
  version BIGINT NOT NULL,
  updated_by VARCHAR(120) NOT NULL,
  updated_at TIMESTAMP NOT NULL,
  note VARCHAR(200)
);
