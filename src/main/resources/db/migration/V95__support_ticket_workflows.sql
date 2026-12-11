ALTER TABLE workflow_instances ADD CONSTRAINT uq_workflow_instance_tenant_id UNIQUE (tenant_id, id);

CREATE TABLE support_ticket_workflows (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  ticket_id BIGINT NOT NULL,
  actor_id BIGINT NOT NULL,
  actor VARCHAR(100) NOT NULL,
  reason VARCHAR(2000) NOT NULL,
  ticket_version BIGINT NOT NULL,
  request_key VARBINARY(100) NOT NULL,
  request_hash VARCHAR(64) NOT NULL,
  workflow_id BIGINT NOT NULL,
  definition_key VARCHAR(100) NOT NULL,
  definition_version INT NOT NULL,
  created_at TIMESTAMP(6) NOT NULL,
  CONSTRAINT fk_support_workflow_ticket FOREIGN KEY (tenant_id, ticket_id) REFERENCES support_tickets(tenant_id, id),
  CONSTRAINT fk_support_workflow_instance FOREIGN KEY (tenant_id, workflow_id) REFERENCES workflow_instances(tenant_id, id),
  CONSTRAINT uq_support_workflow_instance UNIQUE (workflow_id),
  CONSTRAINT uq_support_workflow_request UNIQUE (tenant_id, ticket_id, actor_id, request_key)
);
CREATE INDEX idx_support_workflow_list ON support_ticket_workflows (tenant_id, ticket_id, id);
