CREATE TABLE connection_checks (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  data_source_id BIGINT NOT NULL,
  config_version BIGINT NOT NULL,
  success BOOLEAN NOT NULL,
  message VARCHAR(255),
  latency_ms BIGINT NOT NULL,
  checked_at TIMESTAMP NOT NULL
);
CREATE INDEX idx_connection_check_source ON connection_checks (tenant_id, data_source_id, id);
