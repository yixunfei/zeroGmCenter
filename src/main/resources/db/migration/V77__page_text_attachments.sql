CREATE TABLE page_attachments (
  id VARCHAR(36) PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  owner_id BIGINT NOT NULL,
  game_id BIGINT NOT NULL,
  environment_id BIGINT NOT NULL,
  zone_id BIGINT NOT NULL,
  filename VARCHAR(200) NOT NULL,
  bytes_count INT NOT NULL,
  sha256 VARCHAR(64) NOT NULL,
  expires_at TIMESTAMP NOT NULL,
  content MEDIUMBLOB NOT NULL,
  CONSTRAINT fk_page_attachment_owner FOREIGN KEY (owner_id) REFERENCES users(id) ON DELETE CASCADE
);
CREATE INDEX idx_page_attachment_owner ON page_attachments(tenant_id, owner_id, expires_at);
CREATE INDEX idx_page_attachment_expiry ON page_attachments(expires_at, id);
