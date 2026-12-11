CREATE TABLE page_assets (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  owner_id BIGINT NOT NULL,
  team_id BIGINT,
  kind VARCHAR(20) NOT NULL,
  name VARCHAR(150) NOT NULL,
  tags VARCHAR(500) NOT NULL,
  cover_color VARCHAR(7),
  revision BIGINT NOT NULL,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_page_asset_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id),
  CONSTRAINT fk_page_asset_owner FOREIGN KEY (owner_id) REFERENCES users(id) ON DELETE CASCADE,
  CONSTRAINT fk_page_asset_team FOREIGN KEY (team_id) REFERENCES teams(id) ON DELETE SET NULL
);
CREATE INDEX idx_page_asset_tenant ON page_assets (tenant_id, updated_at, id);

CREATE TABLE page_asset_revisions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  asset_id BIGINT NOT NULL,
  revision BIGINT NOT NULL,
  config_json VARCHAR(8000) NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_by VARCHAR(100) NOT NULL,
  CONSTRAINT fk_page_asset_revision_asset FOREIGN KEY (asset_id) REFERENCES page_assets(id) ON DELETE CASCADE,
  CONSTRAINT uq_page_asset_revision UNIQUE (asset_id, revision)
);
