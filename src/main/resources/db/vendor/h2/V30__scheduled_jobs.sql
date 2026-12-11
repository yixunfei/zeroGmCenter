CREATE TABLE scheduled_jobs (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  job_key VARCHAR(160) NOT NULL,
  name VARCHAR(160) NOT NULL,
  task_type VARCHAR(30) NOT NULL,
  target_ref VARCHAR(200) NOT NULL,
  cron_expression VARCHAR(120) NOT NULL,
  timezone VARCHAR(80) NOT NULL DEFAULT 'UTC',
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  max_retries INT NOT NULL DEFAULT 3,
  notify_on_failure BOOLEAN NOT NULL DEFAULT FALSE,
  approval_required BOOLEAN NOT NULL DEFAULT FALSE,
  idempotent BOOLEAN NOT NULL DEFAULT TRUE,
  game_id BIGINT,
  environment_id BIGINT,
  status VARCHAR(30) NOT NULL DEFAULT 'ACTIVE',
  next_run_at TIMESTAMP NULL,
  last_run_at TIMESTAMP NULL,
  created_by VARCHAR(100),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  version BIGINT NOT NULL DEFAULT 0,
  CONSTRAINT uq_scheduled_job_key UNIQUE (tenant_id, job_key),
  CONSTRAINT fk_scheduled_job_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);
CREATE INDEX idx_scheduled_jobs_due ON scheduled_jobs(enabled, next_run_at, tenant_id);

CREATE TABLE scheduled_job_runs (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  job_id BIGINT NOT NULL,
  status VARCHAR(30) NOT NULL DEFAULT 'QUEUED',
  idempotency_key VARCHAR(240) NOT NULL,
  attempt_count INT NOT NULL DEFAULT 0,
  next_attempt_at TIMESTAMP NULL,
  error_summary VARCHAR(1000),
  started_at TIMESTAMP NULL,
  finished_at TIMESTAMP NULL,
  triggered_by VARCHAR(100),
  payload_json VARCHAR(10000),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_scheduled_run_idem UNIQUE (tenant_id, idempotency_key),
  CONSTRAINT fk_scheduled_run_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE,
  CONSTRAINT fk_scheduled_run_job FOREIGN KEY (job_id) REFERENCES scheduled_jobs(id) ON DELETE CASCADE
);
CREATE INDEX idx_scheduled_runs_job ON scheduled_job_runs(tenant_id, job_id, created_at);
