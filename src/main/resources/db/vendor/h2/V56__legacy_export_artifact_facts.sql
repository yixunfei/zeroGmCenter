CREATE TABLE legacy_export_artifact_facts (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  export_job_id BIGINT NOT NULL,
  schema_version INT NOT NULL,
  payload_json VARCHAR(1000000) NOT NULL,
  payload_sha256 VARCHAR(64) NOT NULL,
  generated_at TIMESTAMP(6) NOT NULL,
  CONSTRAINT uq_legacy_artifact_facts_job UNIQUE (tenant_id, export_job_id),
  CONSTRAINT fk_legacy_artifact_facts_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE,
  CONSTRAINT fk_legacy_artifact_facts_job FOREIGN KEY (export_job_id) REFERENCES export_jobs(id) ON DELETE CASCADE
);

ALTER TABLE export_jobs ADD COLUMN artifact_facts_id BIGINT NULL;

ALTER TABLE export_jobs ADD CONSTRAINT fk_export_job_artifact_facts
  FOREIGN KEY (artifact_facts_id) REFERENCES legacy_export_artifact_facts(id) ON DELETE SET NULL;
