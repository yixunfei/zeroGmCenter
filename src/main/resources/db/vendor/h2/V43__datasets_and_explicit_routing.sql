CREATE TABLE logical_datasets (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, game_id BIGINT NOT NULL,
  dataset_key VARCHAR(80) NOT NULL, name VARCHAR(160) NOT NULL, fields_json VARCHAR(16000) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  CONSTRAINT uq_dataset_key UNIQUE (tenant_id, game_id, dataset_key)
);
CREATE TABLE dataset_bindings (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, dataset_id BIGINT NOT NULL,
  data_source_id BIGINT NOT NULL, name VARCHAR(160) NOT NULL, definition_json VARCHAR(16000) NOT NULL,
  enabled BOOLEAN NOT NULL, version BIGINT NOT NULL DEFAULT 0,
  FOREIGN KEY (dataset_id) REFERENCES logical_datasets(id),
  FOREIGN KEY (data_source_id) REFERENCES data_sources(id)
);
CREATE INDEX idx_binding_scope ON dataset_bindings (tenant_id, dataset_id);
CREATE TABLE dataset_routes (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, dataset_id BIGINT NOT NULL,
  binding_id BIGINT NOT NULL, name VARCHAR(120) NOT NULL, scope_json VARCHAR(4000) NOT NULL,
  priority INT NOT NULL, enabled BOOLEAN NOT NULL, version BIGINT NOT NULL DEFAULT 0,
  FOREIGN KEY (dataset_id) REFERENCES logical_datasets(id),
  FOREIGN KEY (binding_id) REFERENCES dataset_bindings(id)
);
CREATE INDEX idx_dataset_route_scope ON dataset_routes (tenant_id, dataset_id, priority);
CREATE TABLE dataset_grants (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, dataset_id BIGINT NOT NULL,
  subject_type VARCHAR(20) NOT NULL, subject VARCHAR(160) NOT NULL, scope_json VARCHAR(4000) NOT NULL,
  FOREIGN KEY (dataset_id) REFERENCES logical_datasets(id)
);
CREATE INDEX idx_dataset_grant_scope ON dataset_grants (tenant_id, dataset_id);
CREATE TABLE project_dimensions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, game_id BIGINT NOT NULL,
  kind VARCHAR(20) NOT NULL, dimension_key VARCHAR(80) NOT NULL, name VARCHAR(120) NOT NULL,
  CONSTRAINT uq_project_dimension UNIQUE (tenant_id, game_id, kind, dimension_key)
);
