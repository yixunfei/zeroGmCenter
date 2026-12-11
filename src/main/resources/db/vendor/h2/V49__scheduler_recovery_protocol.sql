-- H08 恢复/取消裁决协议（R4）：run 租约/fencing/取消意图列、claim 台账、EXPORT 幂等键。
ALTER TABLE scheduled_job_runs ADD COLUMN fencing_token BIGINT NOT NULL DEFAULT 1;
ALTER TABLE scheduled_job_runs ADD COLUMN owner_id VARCHAR(64) NULL;
ALTER TABLE scheduled_job_runs ADD COLUMN lease_until TIMESTAMP NULL;
ALTER TABLE scheduled_job_runs ADD COLUMN cancel_requested VARCHAR(200) NULL;
ALTER TABLE scheduled_job_runs ADD COLUMN cancelling VARCHAR(200) NULL;
ALTER TABLE scheduled_job_runs ADD COLUMN submit_started_at TIMESTAMP NULL;
ALTER TABLE scheduled_job_runs ADD COLUMN related_entity_type VARCHAR(30) NULL;
ALTER TABLE scheduled_job_runs ADD COLUMN related_entity_id BIGINT NULL;
ALTER TABLE scheduled_job_runs ADD COLUMN result_summary VARCHAR(1000) NULL;
CREATE INDEX idx_scheduled_runs_lease ON scheduled_job_runs(status, lease_until);

CREATE TABLE scheduled_job_claim (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  job_id BIGINT NOT NULL,
  due_at TIMESTAMP NOT NULL,
  idempotency_key VARCHAR(190) NOT NULL,
  state VARCHAR(16) NOT NULL,
  claimed_at TIMESTAMP NOT NULL,
  claim_owner VARCHAR(64) NOT NULL,
  run_id BIGINT NULL,
  CONSTRAINT uq_scheduled_claim_idem UNIQUE (tenant_id, idempotency_key),
  CONSTRAINT fk_scheduled_claim_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE,
  CONSTRAINT fk_scheduled_claim_job FOREIGN KEY (job_id) REFERENCES scheduled_jobs(id) ON DELETE CASCADE
);
CREATE INDEX idx_scheduled_claim_state ON scheduled_job_claim(state, run_id);

ALTER TABLE export_jobs ADD COLUMN request_key VARCHAR(190) NULL;
ALTER TABLE export_jobs ADD COLUMN request_hash VARCHAR(128) NULL;
ALTER TABLE export_jobs ADD CONSTRAINT uq_export_request_key UNIQUE (tenant_id, request_key);
