-- Roadmap 4.2/4.3/4.4/4.5/4.8/4.10: unified resource metomodel, query/command/page
-- definitions, export jobs, field policies, entitlements, usage and licenses.

CREATE TABLE resource_definitions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  resource_key VARCHAR(200) NOT NULL,
  kind VARCHAR(60) NOT NULL,
  scope VARCHAR(60) NOT NULL DEFAULT 'TENANT',
  game_id BIGINT,
  environment_id BIGINT,
  schema_json VARCHAR(16000) NOT NULL,
  capabilities_json VARCHAR(4000),
  permissions_json VARCHAR(4000),
  ui_json VARCHAR(8000),
  status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
  active_version_id BIGINT,
  version BIGINT NOT NULL DEFAULT 0,
  created_by VARCHAR(100),
  updated_by VARCHAR(100),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_resource_definition UNIQUE (tenant_id, resource_key),
  CONSTRAINT fk_resource_definition_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);
CREATE INDEX idx_resource_definition_kind ON resource_definitions(tenant_id, kind, status);

CREATE TABLE resource_versions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  resource_id BIGINT NOT NULL,
  version_number INT NOT NULL,
  status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
  schema_json VARCHAR(16000) NOT NULL,
  content_hash VARCHAR(64) NOT NULL,
  change_note VARCHAR(500),
  created_by VARCHAR(100),
  published_by VARCHAR(100),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  published_at TIMESTAMP,
  CONSTRAINT uq_resource_version UNIQUE (resource_id, version_number),
  CONSTRAINT fk_resource_version_definition FOREIGN KEY (resource_id) REFERENCES resource_definitions(id) ON DELETE CASCADE,
  CONSTRAINT fk_resource_version_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);
CREATE INDEX idx_resource_version_tenant ON resource_versions(tenant_id, resource_id, status);

CREATE TABLE resource_references (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  resource_id BIGINT NOT NULL,
  reference_key VARCHAR(200) NOT NULL,
  reference_kind VARCHAR(60) NOT NULL,
  optional BOOLEAN NOT NULL DEFAULT FALSE,
  CONSTRAINT uq_resource_reference UNIQUE (resource_id, reference_key),
  CONSTRAINT fk_resource_reference_definition FOREIGN KEY (resource_id) REFERENCES resource_definitions(id) ON DELETE CASCADE
);
CREATE INDEX idx_resource_reference_target ON resource_references(tenant_id, reference_key);

CREATE TABLE config_releases (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  release_key VARCHAR(160) NOT NULL,
  manifest_json VARCHAR(16000) NOT NULL,
  signature VARCHAR(200),
  status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
  dry_run_report VARCHAR(8000),
  created_by VARCHAR(100),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  applied_at TIMESTAMP,
  CONSTRAINT uq_config_release UNIQUE (tenant_id, release_key),
  CONSTRAINT fk_config_release_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE query_definitions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  query_key VARCHAR(160) NOT NULL,
  name VARCHAR(160) NOT NULL,
  source_kind VARCHAR(30) NOT NULL DEFAULT 'JPA',
  source_ref VARCHAR(200),
  definition_json VARCHAR(16000) NOT NULL,
  status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
  version BIGINT NOT NULL DEFAULT 0,
  created_by VARCHAR(100),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_query_definition UNIQUE (tenant_id, query_key),
  CONSTRAINT fk_query_definition_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE saved_views (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  query_key VARCHAR(160) NOT NULL,
  view_key VARCHAR(160) NOT NULL,
  name VARCHAR(160) NOT NULL,
  filters_json VARCHAR(8000) NOT NULL,
  shared BOOLEAN NOT NULL DEFAULT FALSE,
  owner VARCHAR(100),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_saved_view UNIQUE (tenant_id, query_key, view_key),
  CONSTRAINT fk_saved_view_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE command_definitions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  command_key VARCHAR(160) NOT NULL,
  name VARCHAR(160) NOT NULL,
  category VARCHAR(60),
  risk_level VARCHAR(20) NOT NULL DEFAULT 'LOW',
  input_schema_json VARCHAR(16000) NOT NULL,
  target_spec_json VARCHAR(4000),
  preview_spec_json VARCHAR(4000),
  executor_kind VARCHAR(40) NOT NULL DEFAULT 'REMOTE',
  executor_ref VARCHAR(300),
  compensator_ref VARCHAR(300),
  approval_required BOOLEAN NOT NULL DEFAULT FALSE,
  idempotent BOOLEAN NOT NULL DEFAULT TRUE,
  requires_permission VARCHAR(180),
  status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
  version BIGINT NOT NULL DEFAULT 0,
  created_by VARCHAR(100),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_command_definition UNIQUE (tenant_id, command_key),
  CONSTRAINT fk_command_definition_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

ALTER TABLE operation_tasks ADD COLUMN command_key VARCHAR(160);
ALTER TABLE operation_tasks ADD COLUMN game_id BIGINT;
ALTER TABLE operation_tasks ADD COLUMN environment_id BIGINT;
ALTER TABLE operation_tasks ADD COLUMN total_items INT NOT NULL DEFAULT 0;
ALTER TABLE operation_tasks ADD COLUMN failed_items INT NOT NULL DEFAULT 0;
ALTER TABLE operation_tasks ADD COLUMN succeeded_items INT NOT NULL DEFAULT 0;
ALTER TABLE operation_tasks ADD COLUMN idempotency_scope VARCHAR(200);
ALTER TABLE operation_tasks ADD COLUMN lease_until TIMESTAMP NULL;
ALTER TABLE operation_tasks ADD COLUMN worker_id VARCHAR(100);
ALTER TABLE operation_tasks ADD COLUMN attempt_count INT NOT NULL DEFAULT 0;
ALTER TABLE operation_tasks ADD COLUMN max_attempts INT NOT NULL DEFAULT 3;
ALTER TABLE operation_tasks ADD COLUMN next_attempt_at TIMESTAMP NULL;
ALTER TABLE operation_tasks ADD COLUMN failure_class VARCHAR(30);
ALTER TABLE operation_tasks ADD COLUMN review_reason VARCHAR(500);
CREATE INDEX idx_operation_task_due ON operation_tasks(status, next_attempt_at);

ALTER TABLE page_definitions ADD COLUMN definition_version INT NOT NULL DEFAULT 1;
ALTER TABLE page_definitions ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'DRAFT';
ALTER TABLE page_definitions ADD COLUMN active_revision BIGINT;
ALTER TABLE page_definitions ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE page_definitions ADD COLUMN created_by VARCHAR(100);
ALTER TABLE page_definitions ADD COLUMN updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP;

CREATE TABLE export_jobs (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  query_key VARCHAR(160) NOT NULL,
  query_json VARCHAR(8000),
  format VARCHAR(10) NOT NULL DEFAULT 'CSV',
  status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
  requested_by VARCHAR(100),
  approved_by VARCHAR(100),
  approval_state VARCHAR(20) NOT NULL DEFAULT 'NOT_REQUIRED',
  row_count INT NOT NULL DEFAULT 0,
  object_key VARCHAR(500),
  watermark VARCHAR(160),
  download_token VARCHAR(160),
  token_expires_at TIMESTAMP,
  download_count INT NOT NULL DEFAULT 0,
  failure_reason VARCHAR(1000),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_export_job_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);
CREATE INDEX idx_export_job_tenant ON export_jobs(tenant_id, status, created_at);

CREATE TABLE field_policies (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  resource_kind VARCHAR(60) NOT NULL,
  field_name VARCHAR(120) NOT NULL,
  classification VARCHAR(30) NOT NULL DEFAULT 'INTERNAL',
  masked BOOLEAN NOT NULL DEFAULT FALSE,
  mask_pattern VARCHAR(60),
  view_permission VARCHAR(180),
  edit_permission VARCHAR(180),
  search_permission VARCHAR(180),
  export_permission VARCHAR(180),
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_field_policy UNIQUE (tenant_id, resource_kind, field_name),
  CONSTRAINT fk_field_policy_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE decryption_grants (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  field_policy_id BIGINT NOT NULL,
  resource_kind VARCHAR(60) NOT NULL,
  resource_id VARCHAR(180),
  reason VARCHAR(500) NOT NULL,
  granted_to VARCHAR(100) NOT NULL,
  approved_by VARCHAR(100),
  status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
  expires_at TIMESTAMP,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_decryption_grant_policy FOREIGN KEY (field_policy_id) REFERENCES field_policies(id) ON DELETE CASCADE,
  CONSTRAINT fk_decryption_grant_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE admin_mfa_factors (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  factor_type VARCHAR(20) NOT NULL DEFAULT 'TOTP',
  secret_reference VARCHAR(255) NOT NULL,
  label VARCHAR(120),
  confirmed BOOLEAN NOT NULL DEFAULT FALSE,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  last_used_at TIMESTAMP,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_mfa_factor UNIQUE (tenant_id, user_id, factor_type),
  CONSTRAINT fk_mfa_factor_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE entitlements (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  feature_key VARCHAR(120) NOT NULL,
  plan_key VARCHAR(60) NOT NULL,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  limit_value BIGINT,
  source VARCHAR(30) NOT NULL DEFAULT 'PLAN',
  expires_at TIMESTAMP,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_entitlement UNIQUE (tenant_id, feature_key),
  CONSTRAINT fk_entitlement_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE usage_events (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  usage_key VARCHAR(60) NOT NULL,
  quantity BIGINT NOT NULL DEFAULT 1,
  game_id BIGINT,
  environment_id BIGINT,
  reference VARCHAR(200),
  actor VARCHAR(100),
  recorded_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  billed BOOLEAN NOT NULL DEFAULT FALSE,
  CONSTRAINT fk_usage_event_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);
CREATE INDEX idx_usage_event_tenant ON usage_events(tenant_id, usage_key, recorded_at);

CREATE TABLE license_keys (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  license_key VARCHAR(160) NOT NULL,
  plan_key VARCHAR(60) NOT NULL,
  edition VARCHAR(60),
  seats INT NOT NULL DEFAULT 0,
  license_json VARCHAR(16000) NOT NULL,
  signature VARCHAR(400) NOT NULL,
  status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
  issued_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  expires_at TIMESTAMP NOT NULL,
  grace_days INT NOT NULL DEFAULT 30,
  revoked_at TIMESTAMP,
  CONSTRAINT uq_license_key UNIQUE (license_key),
  CONSTRAINT fk_license_key_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

CREATE TABLE connector_bindings (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  binding_key VARCHAR(160) NOT NULL,
  connector_key VARCHAR(120) NOT NULL,
  game_id BIGINT,
  environment_id BIGINT,
  endpoint_url VARCHAR(1000),
  protocol VARCHAR(20) NOT NULL DEFAULT 'HTTP',
  secret_reference_id BIGINT,
  health_status VARCHAR(30) NOT NULL DEFAULT 'UNKNOWN',
  last_health_at TIMESTAMP,
  status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
  version BIGINT NOT NULL DEFAULT 0,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_connector_binding UNIQUE (tenant_id, binding_key),
  CONSTRAINT fk_connector_binding_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

INSERT INTO field_policies(tenant_id, resource_kind, field_name, classification, masked, mask_pattern, view_permission, edit_permission, search_permission, export_permission)
  SELECT id, 'players', 'gold', 'FINANCIAL', FALSE, NULL, 'players:read', 'players:write', 'players:read', 'players:export' FROM tenants;
INSERT INTO field_policies(tenant_id, resource_kind, field_name, classification, masked, mask_pattern, view_permission, edit_permission, search_permission, export_permission)
  SELECT id, 'players', 'accountId', 'PII', TRUE, 'ACCOUNT', 'players:read', NULL, 'players:read', 'players:export' FROM tenants;

INSERT INTO entitlements(tenant_id, feature_key, plan_key, enabled, limit_value, source)
  SELECT id, 'core.platform', 'COMMUNITY', TRUE, NULL, 'PLAN' FROM tenants;
