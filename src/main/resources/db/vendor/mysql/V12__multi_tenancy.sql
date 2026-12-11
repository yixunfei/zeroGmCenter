-- Multi-tenant foundation. Existing records are assigned to the default tenant.
CREATE TABLE tenants (id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_key VARCHAR(80) NOT NULL UNIQUE, name VARCHAR(160) NOT NULL, status VARCHAR(30) NOT NULL DEFAULT 'ACTIVE', created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP);
INSERT INTO tenants (id, tenant_key, name, status) VALUES (1, 'default', 'Default tenant', 'ACTIVE');
CREATE TABLE tenant_members (id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, user_id BIGINT NOT NULL, role VARCHAR(30) NOT NULL DEFAULT 'OPERATOR', enabled BOOLEAN NOT NULL DEFAULT TRUE, CONSTRAINT uq_tenant_member UNIQUE (tenant_id, user_id), CONSTRAINT fk_member_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE, CONSTRAINT fk_member_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE);
ALTER TABLE users ADD COLUMN tenant_id BIGINT;
UPDATE users SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE users MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE users ADD CONSTRAINT fk_user_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
INSERT INTO tenant_members (tenant_id, user_id, role) SELECT tenant_id, id, role FROM users;
ALTER TABLE audit_logs ADD COLUMN tenant_id BIGINT;
UPDATE audit_logs SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE audit_logs MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE audit_logs ADD CONSTRAINT fk_audit_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_audit_tenant_created ON audit_logs(tenant_id, created_at);

-- Tenant ownership for operational and configuration resources.
ALTER TABLE mail ADD COLUMN tenant_id BIGINT;
UPDATE mail SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE mail MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE mail ADD CONSTRAINT fk_mail_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_mail_tenant_schedule ON mail(tenant_id, status, scheduled_at);

ALTER TABLE announcement ADD COLUMN tenant_id BIGINT;
UPDATE announcement SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE announcement MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE announcement ADD CONSTRAINT fk_announcement_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_announcement_tenant ON announcement(tenant_id);

ALTER TABLE redeem_code ADD COLUMN tenant_id BIGINT;
UPDATE redeem_code SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE redeem_code MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE redeem_code ADD CONSTRAINT fk_redeem_code_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_redeem_code_tenant_batch ON redeem_code(tenant_id, batch_id);

ALTER TABLE redeem_code_batches ADD COLUMN tenant_id BIGINT;
UPDATE redeem_code_batches SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE redeem_code_batches MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE redeem_code_batches ADD CONSTRAINT fk_redeem_batch_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_redeem_batch_tenant ON redeem_code_batches(tenant_id);

ALTER TABLE zone ADD COLUMN tenant_id BIGINT;
UPDATE zone SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE zone MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE zone ADD CONSTRAINT fk_zone_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_zone_tenant ON zone(tenant_id);

ALTER TABLE remote_connections ADD COLUMN tenant_id BIGINT;
UPDATE remote_connections SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE remote_connections MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE remote_connections ADD CONSTRAINT fk_connection_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_connection_tenant ON remote_connections(tenant_id);

ALTER TABLE secret_references ADD COLUMN tenant_id BIGINT;
UPDATE secret_references SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE secret_references MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE secret_references ADD CONSTRAINT fk_secret_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_secret_tenant ON secret_references(tenant_id);

ALTER TABLE data_sources ADD COLUMN tenant_id BIGINT;
UPDATE data_sources SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE data_sources MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE data_sources ADD CONSTRAINT fk_datasource_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_datasource_tenant ON data_sources(tenant_id);

ALTER TABLE sdk_integrations ADD COLUMN tenant_id BIGINT;
UPDATE sdk_integrations SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE sdk_integrations MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE sdk_integrations ADD CONSTRAINT fk_sdk_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_sdk_tenant ON sdk_integrations(tenant_id);

ALTER TABLE api_definitions ADD COLUMN tenant_id BIGINT;
UPDATE api_definitions SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE api_definitions MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE api_definitions ADD CONSTRAINT fk_api_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_api_tenant_module ON api_definitions(tenant_id, module_key);

ALTER TABLE api_parameters ADD COLUMN tenant_id BIGINT;
UPDATE api_parameters SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE api_parameters MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE api_parameters ADD CONSTRAINT fk_api_param_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_api_param_tenant ON api_parameters(tenant_id, api_definition_id);

ALTER TABLE module_api_bindings ADD COLUMN tenant_id BIGINT;
UPDATE module_api_bindings SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE module_api_bindings MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE module_api_bindings ADD CONSTRAINT fk_binding_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_binding_tenant_module ON module_api_bindings(tenant_id, module_key);

ALTER TABLE page_definitions ADD COLUMN tenant_id BIGINT;
UPDATE page_definitions SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE page_definitions MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE page_definitions ADD CONSTRAINT fk_page_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_page_tenant_route ON page_definitions(tenant_id, route);

ALTER TABLE operation_tasks ADD COLUMN tenant_id BIGINT;
UPDATE operation_tasks SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE operation_tasks MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE operation_tasks ADD CONSTRAINT fk_task_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_task_tenant ON operation_tasks(tenant_id, created_at);

ALTER TABLE idempotency_records ADD COLUMN tenant_id BIGINT;
UPDATE idempotency_records SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE idempotency_records MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE idempotency_records ADD CONSTRAINT fk_idempotency_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_idempotency_tenant_key ON idempotency_records(tenant_id, idempotency_key);

ALTER TABLE operation_approvals ADD COLUMN tenant_id BIGINT;
UPDATE operation_approvals SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE operation_approvals MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE operation_approvals ADD CONSTRAINT fk_approval_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_approval_tenant ON operation_approvals(tenant_id, created_at);

ALTER TABLE refresh_tokens ADD COLUMN tenant_id BIGINT;
UPDATE refresh_tokens SET tenant_id = 1 WHERE tenant_id IS NULL;
ALTER TABLE refresh_tokens MODIFY COLUMN tenant_id BIGINT NOT NULL;
ALTER TABLE refresh_tokens ADD CONSTRAINT fk_refresh_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id);
CREATE INDEX idx_refresh_tenant ON refresh_tokens(tenant_id);
