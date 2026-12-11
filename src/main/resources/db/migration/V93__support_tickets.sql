CREATE TABLE support_tickets (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  created_by_id BIGINT NOT NULL,
  created_by VARCHAR(100) NOT NULL,
  request_key VARBINARY(100) NOT NULL,
  request_hash VARCHAR(64) NOT NULL,
  player_id BIGINT NOT NULL,
  order_id BIGINT,
  command_task_id BIGINT,
  title VARCHAR(120) NOT NULL,
  description VARCHAR(4000) NOT NULL,
  status VARCHAR(20) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  created_at TIMESTAMP(6) NOT NULL,
  updated_at TIMESTAMP(6) NOT NULL,
  CONSTRAINT fk_support_ticket_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id),
  CONSTRAINT uq_support_ticket_request UNIQUE (tenant_id, created_by_id, request_key),
  CONSTRAINT uq_support_ticket_tenant_id UNIQUE (tenant_id, id),
  CONSTRAINT ck_support_ticket_status CHECK (status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED'))
);
CREATE INDEX idx_support_ticket_list ON support_tickets (tenant_id, status, id);

CREATE TABLE support_ticket_entries (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  ticket_id BIGINT NOT NULL,
  actor_id BIGINT NOT NULL,
  actor VARCHAR(100) NOT NULL,
  request_key VARBINARY(100) NOT NULL,
  request_hash VARCHAR(64) NOT NULL,
  body VARCHAR(2000) NOT NULL,
  from_status VARCHAR(20),
  to_status VARCHAR(20),
  created_at TIMESTAMP(6) NOT NULL,
  CONSTRAINT fk_support_entry_ticket FOREIGN KEY (tenant_id, ticket_id) REFERENCES support_tickets(tenant_id, id),
  CONSTRAINT uq_support_entry_request UNIQUE (tenant_id, ticket_id, actor_id, request_key)
);
CREATE INDEX idx_support_entry_list ON support_ticket_entries (tenant_id, ticket_id, id);

INSERT INTO permissions(permission_key, resource, action, description)
VALUES ('support:read', 'support', 'read', 'Read tenant customer support tickets'),
       ('support:write', 'support', 'write', 'Create and handle tenant customer support tickets');
INSERT INTO role_permissions(role_id, permission_id)
SELECT r.id, p.id FROM roles r JOIN permissions p ON p.permission_key IN ('support:read', 'support:write')
WHERE r.role_key = 'ADMIN';
