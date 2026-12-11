CREATE TABLE config_revisions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  resource_kind VARCHAR(40) NOT NULL,
  resource_id BIGINT NOT NULL,
  revision BIGINT NOT NULL,
  content_hash VARCHAR(64) NOT NULL,
  snapshot_json VARCHAR(16000) NOT NULL,
  stage VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  canary_percent INT NOT NULL DEFAULT 0,
  created_by VARCHAR(100),
  published_by VARCHAR(100),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  published_at TIMESTAMP NULL,
  CONSTRAINT fk_config_revision_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id),
  CONSTRAINT uq_config_revision_number UNIQUE (tenant_id, resource_kind, resource_id, revision)
);
CREATE INDEX idx_config_revision_resource ON config_revisions(tenant_id, resource_kind, resource_id, revision);
CREATE INDEX idx_config_revision_stage ON config_revisions(tenant_id, resource_kind, resource_id, stage);
