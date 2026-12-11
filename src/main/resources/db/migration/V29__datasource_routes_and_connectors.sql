-- Data source enterprise routing: scope-based route selection (game/environment/zone),
-- purpose, primary/backup roles, priority and per-route connector health.
CREATE TABLE data_source_routes (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  data_source_id BIGINT NOT NULL,
  game_id BIGINT,
  environment_id BIGINT,
  zone_id BIGINT,
  route_key VARCHAR(120) NOT NULL,
  purpose VARCHAR(40) NOT NULL DEFAULT 'DEFAULT',
  role VARCHAR(20) NOT NULL DEFAULT 'PRIMARY',
  priority INT NOT NULL DEFAULT 0,
  weight INT NOT NULL DEFAULT 100,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  health_status VARCHAR(20) NOT NULL DEFAULT 'UNKNOWN',
  last_tested_at TIMESTAMP NULL,
  last_success_at TIMESTAMP NULL,
  latency_ms INT NULL,
  last_error VARCHAR(500),
  consecutive_failures INT NOT NULL DEFAULT 0,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_datasource_route UNIQUE (tenant_id, game_id, environment_id, zone_id, purpose, role, data_source_id),
  CONSTRAINT fk_datasource_route_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE,
  CONSTRAINT fk_datasource_route_source FOREIGN KEY (data_source_id) REFERENCES data_sources(id) ON DELETE CASCADE
);
CREATE INDEX idx_datasource_routes_scope ON data_source_routes(tenant_id, game_id, environment_id, zone_id, purpose, role, priority, health_status);
CREATE INDEX idx_datasource_routes_source ON data_source_routes(data_source_id);
