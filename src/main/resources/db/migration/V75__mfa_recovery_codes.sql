CREATE TABLE mfa_recovery_codes (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  code_hash VARCHAR(64) NOT NULL,
  created_at TIMESTAMP NOT NULL,
  consumed_at TIMESTAMP NULL,
  revoked_at TIMESTAMP NULL,
  CONSTRAINT uq_mfa_recovery_hash UNIQUE (tenant_id, user_id, code_hash),
  CONSTRAINT fk_mfa_recovery_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);
CREATE INDEX idx_mfa_recovery_active ON mfa_recovery_codes(tenant_id, user_id, consumed_at, revoked_at);
