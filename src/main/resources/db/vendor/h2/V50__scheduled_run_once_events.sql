-- H08 D04（UNKNOWN-RESOLUTION-01 / AUDIT-NOTIFY-01）：有界一次性告警的原子首次判据。
-- 唯一键 (tenant_id, run_id, action) 是线性化点：并发裁决恰有一方插入成功；
-- 标记与审计事实在同一短事务提交。替代原先"模糊 LIKE 读查再写"的非原子窗口。
CREATE TABLE scheduled_run_once_events (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  run_id BIGINT NOT NULL,
  action VARCHAR(80) NOT NULL,
  created_at TIMESTAMP NOT NULL,
  CONSTRAINT uq_sched_run_once UNIQUE (tenant_id, run_id, action),
  CONSTRAINT fk_sched_run_once_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);
CREATE INDEX idx_sched_run_once_run ON scheduled_run_once_events(tenant_id, run_id);
