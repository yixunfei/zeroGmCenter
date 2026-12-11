CREATE TABLE tenant_brand_configs (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 tenant_id BIGINT NOT NULL UNIQUE,
 current_revision BIGINT NULL,
 version BIGINT NOT NULL DEFAULT 0,
 updated_by VARCHAR(100),
 updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 CONSTRAINT fk_brand_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);
INSERT INTO permissions(permission_key,resource,action,description) VALUES ('branding:read','branding','read','Read tenant branding'),('branding:write','branding','write','Edit tenant branding'),('branding:release','branding','release','Publish and rollback tenant branding');
INSERT INTO role_permissions(role_id,permission_id) SELECT r.id,p.id FROM roles r CROSS JOIN permissions p WHERE r.role_key='ADMIN' AND p.permission_key IN ('branding:read','branding:write','branding:release');
INSERT INTO role_permissions(role_id,permission_id) SELECT r.id,p.id FROM roles r JOIN permissions p ON p.permission_key='branding:read' WHERE r.role_key IN ('OPERATOR','VIEWER','APPROVER');
INSERT INTO tenant_brand_configs(tenant_id) SELECT id FROM tenants;
