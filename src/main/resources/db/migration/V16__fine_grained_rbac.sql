CREATE TABLE permissions (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 permission_key VARCHAR(150) NOT NULL UNIQUE,
 resource VARCHAR(80) NOT NULL,
 action VARCHAR(80) NOT NULL,
 description VARCHAR(500),
 enabled BOOLEAN NOT NULL DEFAULT TRUE,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE roles (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 role_key VARCHAR(80) NOT NULL,
 identity_key VARCHAR(180) NOT NULL UNIQUE,
 tenant_id BIGINT NULL,
 display_name VARCHAR(120) NOT NULL,
 built_in BOOLEAN NOT NULL DEFAULT FALSE,
 enabled BOOLEAN NOT NULL DEFAULT TRUE,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 CONSTRAINT fk_role_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);
CREATE TABLE role_permissions (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 role_id BIGINT NOT NULL,
 permission_id BIGINT NOT NULL,
 CONSTRAINT uq_role_permission UNIQUE(role_id, permission_id),
 CONSTRAINT fk_role_permission_role FOREIGN KEY(role_id) REFERENCES roles(id) ON DELETE CASCADE,
 CONSTRAINT fk_role_permission_permission FOREIGN KEY(permission_id) REFERENCES permissions(id) ON DELETE CASCADE
);
CREATE TABLE resource_scopes (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 tenant_id BIGINT NOT NULL,
 scope_type VARCHAR(50) NOT NULL,
 scope_key VARCHAR(150) NOT NULL,
 scope_value VARCHAR(500),
 enabled BOOLEAN NOT NULL DEFAULT TRUE,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 CONSTRAINT uq_resource_scope UNIQUE(tenant_id, scope_type, scope_key),
 CONSTRAINT fk_scope_tenant FOREIGN KEY(tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);
CREATE TABLE member_role_assignments (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 tenant_member_id BIGINT NOT NULL,
 role_id BIGINT NOT NULL,
 scope_id BIGINT NOT NULL,
 enabled BOOLEAN NOT NULL DEFAULT TRUE,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 CONSTRAINT uq_member_role_scope UNIQUE(tenant_member_id, role_id, scope_id),
 CONSTRAINT fk_assignment_member FOREIGN KEY(tenant_member_id) REFERENCES tenant_members(id) ON DELETE CASCADE,
 CONSTRAINT fk_assignment_role FOREIGN KEY(role_id) REFERENCES roles(id) ON DELETE CASCADE,
 CONSTRAINT fk_assignment_scope FOREIGN KEY(scope_id) REFERENCES resource_scopes(id) ON DELETE CASCADE
);
INSERT INTO permissions(permission_key,resource,action,description) VALUES
 ('users:read','users','read','Read users'),('users:manage','users','manage','Manage users'),
 ('config:read','config','read','Read configuration'),('config:write','config','write','Edit configuration'),('config:release','config','release','Publish, rollback and canary configuration'),
 ('secret:rotate','secret','rotate','Rotate secret references'),('connection:test','connection','test','Test remote connection'),
 ('module:execute','module','execute','Execute a published module'),('datasource:execute','datasource','execute','Execute a data source'),('sdk:execute','sdk','execute','Execute an SDK integration'),
 ('players:read','players','read','Read players'),('players:write','players','write','Update players'),
 ('analytics:read','analytics','read','Read analytics'),('analytics:write','analytics','write','Write analytics facts'),('payments:write','payments','write','Write payment facts'),
 ('audit:read','audit','read','Read audit logs'),('dashboard:read','dashboard','read','Read dashboard'),
 ('operations:read','operations','read','Read operations'),('operations:submit','operations','submit','Submit operations'),('operations:approve','operations','approve','Approve operations'),('operations:execute','operations','execute','Execute operations');
INSERT INTO roles(role_key,identity_key,tenant_id,display_name,built_in) VALUES ('ADMIN','SYSTEM_ADMIN',NULL,'Administrator',TRUE),('OPERATOR','SYSTEM_OPERATOR',NULL,'Operator',TRUE),('VIEWER','SYSTEM_VIEWER',NULL,'Viewer',TRUE),('APPROVER','SYSTEM_APPROVER',NULL,'Approver',TRUE);
INSERT INTO resource_scopes(tenant_id,scope_type,scope_key,scope_value) SELECT id,'TENANT','*',NULL FROM tenants;
INSERT INTO tenant_members(tenant_id,user_id,role,enabled) SELECT u.tenant_id,u.id,u.role,TRUE FROM users u WHERE NOT EXISTS (SELECT 1 FROM tenant_members m WHERE m.tenant_id=u.tenant_id AND m.user_id=u.id);
INSERT INTO member_role_assignments(tenant_member_id,role_id,scope_id)
 SELECT m.id,r.id,s.id FROM tenant_members m JOIN roles r ON r.role_key=m.role AND r.tenant_id IS NULL JOIN resource_scopes s ON s.tenant_id=m.tenant_id AND s.scope_type='TENANT' AND s.scope_key='*';
INSERT INTO role_permissions(role_id,permission_id) SELECT r.id,p.id FROM roles r CROSS JOIN permissions p WHERE r.role_key='ADMIN';
INSERT INTO role_permissions(role_id,permission_id) SELECT r.id,p.id FROM roles r JOIN permissions p ON p.permission_key IN ('operations:read','operations:submit','config:read','analytics:read','players:read','module:execute','datasource:execute','sdk:execute','audit:read','dashboard:read') WHERE r.role_key='OPERATOR';
INSERT INTO role_permissions(role_id,permission_id) SELECT r.id,p.id FROM roles r JOIN permissions p ON p.permission_key IN ('operations:read','config:read','analytics:read','players:read','audit:read','dashboard:read') WHERE r.role_key='VIEWER';
INSERT INTO role_permissions(role_id,permission_id) SELECT r.id,p.id FROM roles r JOIN permissions p ON p.permission_key IN ('operations:read','operations:approve','audit:read') WHERE r.role_key='APPROVER';
