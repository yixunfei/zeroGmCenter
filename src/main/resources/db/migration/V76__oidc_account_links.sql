CREATE TABLE oidc_account_links (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  issuer VARCHAR(512) NOT NULL,
  identity_hash VARCHAR(64) NOT NULL,
  enabled BOOLEAN NOT NULL,
  generation BIGINT NOT NULL,
  created_at TIMESTAMP NOT NULL,
  updated_at TIMESTAMP NOT NULL,
  CONSTRAINT uq_oidc_external_identity UNIQUE (identity_hash),
  CONSTRAINT fk_oidc_link_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);
CREATE INDEX idx_oidc_tenant_user ON oidc_account_links(tenant_id, user_id);
ALTER TABLE refresh_tokens ADD COLUMN oidc_link_id BIGINT;
ALTER TABLE refresh_tokens ADD COLUMN oidc_link_generation BIGINT;
