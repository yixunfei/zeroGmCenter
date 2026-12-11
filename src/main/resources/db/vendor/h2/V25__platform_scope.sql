-- Roadmap 4.1: tenant/game/environment center, teams, quotas and lifecycle events.
ALTER TABLE tenants ADD COLUMN timezone VARCHAR(64) NOT NULL DEFAULT 'UTC';
ALTER TABLE tenants ADD COLUMN locale VARCHAR(20) NOT NULL DEFAULT 'en';
ALTER TABLE tenants ADD COLUMN currency VARCHAR(10) NOT NULL DEFAULT 'USD';
ALTER TABLE tenants ADD COLUMN data_region VARCHAR(60) NOT NULL DEFAULT 'default';
ALTER TABLE tenants ADD COLUMN plan_key VARCHAR(60) NOT NULL DEFAULT 'COMMUNITY';
ALTER TABLE tenants ADD COLUMN lifecycle_state VARCHAR(30) NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE tenants ADD COLUMN read_only_reason VARCHAR(300);
ALTER TABLE tenants ADD COLUMN suspended_at TIMESTAMP NULL;
ALTER TABLE tenants ADD COLUMN archived_at TIMESTAMP NULL;
ALTER TABLE tenants ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

CREATE TABLE games (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  game_key VARCHAR(80) NOT NULL,
  name VARCHAR(160) NOT NULL,
  package_name VARCHAR(200),
  platforms VARCHAR(200) NOT NULL DEFAULT 'PC',
  default_region VARCHAR(60),
  status VARCHAR(30) NOT NULL DEFAULT 'ACTIVE',
  icon_url VARCHAR(500),
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  version BIGINT NOT NULL DEFAULT 0,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_game_key UNIQUE (tenant_id, game_key),
  CONSTRAINT fk_game_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE game_environments (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  game_id BIGINT NOT NULL,
  environment_key VARCHAR(40) NOT NULL,
  name VARCHAR(120) NOT NULL,
  stage VARCHAR(20) NOT NULL DEFAULT 'DEV',
  data_source_id BIGINT,
  status VARCHAR(30) NOT NULL DEFAULT 'ACTIVE',
  maintenance_window VARCHAR(120),
  settings_json VARCHAR(4000),
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  version BIGINT NOT NULL DEFAULT 0,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_game_environment UNIQUE (tenant_id, game_id, environment_key),
  CONSTRAINT fk_environment_game FOREIGN KEY (game_id) REFERENCES games(id) ON DELETE CASCADE,
  CONSTRAINT fk_environment_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

ALTER TABLE regions ADD COLUMN tenant_id BIGINT;
ALTER TABLE regions ADD COLUMN game_id BIGINT;
ALTER TABLE regions ADD COLUMN parent_id BIGINT;
ALTER TABLE regions ADD COLUMN maintenance_window VARCHAR(120);
ALTER TABLE regions ADD COLUMN tags VARCHAR(500);
UPDATE regions SET tenant_id = 1 WHERE tenant_id IS NULL;
CREATE INDEX idx_regions_scope ON regions(tenant_id, game_id);

ALTER TABLE zone ADD COLUMN region_id BIGINT;
ALTER TABLE zone ADD COLUMN maintenance_window VARCHAR(120);
ALTER TABLE zone ADD COLUMN tags VARCHAR(500);
CREATE INDEX idx_zone_scope ON zone(tenant_id, region_id);

CREATE TABLE teams (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  team_key VARCHAR(80) NOT NULL,
  name VARCHAR(160) NOT NULL,
  description VARCHAR(500),
  game_id BIGINT,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_team_key UNIQUE (tenant_id, team_key),
  CONSTRAINT fk_team_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE team_members (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  team_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  team_role VARCHAR(60) NOT NULL DEFAULT 'MEMBER',
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_team_member UNIQUE (team_id, user_id),
  CONSTRAINT fk_team_member_team FOREIGN KEY (team_id) REFERENCES teams(id) ON DELETE CASCADE,
  CONSTRAINT fk_team_member_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE tenant_quotas (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  quota_key VARCHAR(60) NOT NULL,
  limit_value BIGINT NOT NULL DEFAULT 0,
  used_value BIGINT NOT NULL DEFAULT 0,
  enforced BOOLEAN NOT NULL DEFAULT TRUE,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_tenant_quota UNIQUE (tenant_id, quota_key),
  CONSTRAINT fk_quota_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE tenant_lifecycle_events (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  event_type VARCHAR(60) NOT NULL,
  from_state VARCHAR(30),
  to_state VARCHAR(30),
  reason VARCHAR(500),
  actor VARCHAR(100),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_tenant_lifecycle_event FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

ALTER TABLE tenant_members ADD COLUMN expires_at TIMESTAMP NULL;
ALTER TABLE tenant_members ADD COLUMN offboarded_at TIMESTAMP NULL;
ALTER TABLE member_role_assignments ADD COLUMN expires_at TIMESTAMP NULL;

ALTER TABLE audit_logs ADD COLUMN game_id BIGINT;
ALTER TABLE audit_logs ADD COLUMN environment_id BIGINT;
ALTER TABLE audit_logs ADD COLUMN trace_id VARCHAR(100);

ALTER TABLE outbox_events ADD COLUMN game_id BIGINT;
ALTER TABLE outbox_events ADD COLUMN environment_id BIGINT;

INSERT INTO tenant_quotas(tenant_id, quota_key, limit_value) SELECT id, 'members', 50 FROM tenants;
INSERT INTO tenant_quotas(tenant_id, quota_key, limit_value) SELECT id, 'games', 5 FROM tenants;
INSERT INTO tenant_quotas(tenant_id, quota_key, limit_value) SELECT id, 'environments', 15 FROM tenants;
INSERT INTO tenant_quotas(tenant_id, quota_key, limit_value) SELECT id, 'plugins', 10 FROM tenants;
INSERT INTO tenant_quotas(tenant_id, quota_key, limit_value) SELECT id, 'task_concurrency', 20 FROM tenants;
INSERT INTO tenant_quotas(tenant_id, quota_key, limit_value) SELECT id, 'export_rows_per_day', 100000 FROM tenants;
INSERT INTO tenant_quotas(tenant_id, quota_key, limit_value) SELECT id, 'api_requests_per_minute', 6000 FROM tenants;
INSERT INTO tenant_quotas(tenant_id, quota_key, limit_value) SELECT id, 'storage_mb', 5120 FROM tenants;
