CREATE TABLE lifecycle_commands (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  command_key VARCHAR(200) NOT NULL,
  resource_kind VARCHAR(80) NOT NULL,
  resource_id VARCHAR(180),
  action VARCHAR(40) NOT NULL,
  expected_revision VARCHAR(100),
  payload VARCHAR(10000),
  status VARCHAR(30) NOT NULL DEFAULT 'QUEUED',
  attempt_count INT NOT NULL DEFAULT 0,
  max_attempts INT NOT NULL DEFAULT 3,
  failure_class VARCHAR(30),
  last_error VARCHAR(2000),
  compensation_state VARCHAR(30) NOT NULL DEFAULT 'NOT_REQUIRED',
  actor VARCHAR(100),
  trace_id VARCHAR(100),
  result VARCHAR(2000),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_lifecycle_command_key UNIQUE(tenant_id, command_key),
  CONSTRAINT fk_lifecycle_command_tenant FOREIGN KEY(tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);
CREATE INDEX idx_lifecycle_command_status ON lifecycle_commands(tenant_id,status,created_at);
