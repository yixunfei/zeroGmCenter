CREATE TABLE dataset_export_usage (
  tenant_id BIGINT NOT NULL, usage_day VARCHAR(10) NOT NULL, used_rows BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id, usage_day)
);
CREATE TABLE dataset_schedules (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, game_id BIGINT NOT NULL,
  owner VARCHAR(100) NOT NULL, name VARCHAR(160) NOT NULL, question_id BIGINT NOT NULL,
  question_version BIGINT NOT NULL, interval_minutes INT NOT NULL, enabled BOOLEAN NOT NULL,
  next_run_at TIMESTAMP NOT NULL, last_run_at TIMESTAMP, version BIGINT NOT NULL DEFAULT 0,
  created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, failure VARCHAR(500)
);
CREATE INDEX idx_dataset_schedule_due ON dataset_schedules(enabled, next_run_at);
CREATE TABLE dataset_execution_jobs (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, game_id BIGINT NOT NULL,
  owner VARCHAR(100) NOT NULL, question_id BIGINT NOT NULL, question_version BIGINT NOT NULL,
  name VARCHAR(160) NOT NULL, schedule_id BIGINT, request_key VARCHAR(100) NOT NULL,
  spec_json TEXT NOT NULL, policy_stamp VARCHAR(64) NOT NULL, status VARCHAR(20) NOT NULL,
  lease_token VARCHAR(40), lease_until TIMESTAMP, attempts INT NOT NULL DEFAULT 0,
  row_count BIGINT NOT NULL DEFAULT 0, byte_count BIGINT NOT NULL DEFAULT 0,
  quota_day VARCHAR(10), quota_tracked BOOLEAN NOT NULL DEFAULT FALSE,
  artifact_key VARCHAR(160), failure VARCHAR(500), consistency VARCHAR(500), expires_at TIMESTAMP,
  created_at TIMESTAMP NOT NULL, started_at TIMESTAMP, finished_at TIMESTAMP,
  CONSTRAINT uq_dataset_job_request UNIQUE (tenant_id, owner, request_key)
);
CREATE INDEX idx_dataset_job_worker ON dataset_execution_jobs(status, lease_until);
CREATE INDEX idx_dataset_job_catalog ON dataset_execution_jobs(tenant_id, game_id, owner, id);
