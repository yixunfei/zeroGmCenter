CREATE TABLE support_evidence_budgets (
  tenant_id BIGINT PRIMARY KEY,
  stored_bytes BIGINT NOT NULL DEFAULT 0,
  CONSTRAINT fk_support_evidence_budget_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id),
  CONSTRAINT ck_support_evidence_budget CHECK (stored_bytes >= 0)
);

CREATE TABLE support_ticket_evidence (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  ticket_id BIGINT NOT NULL,
  actor_id BIGINT NOT NULL,
  actor VARCHAR(100) NOT NULL,
  request_key VARBINARY(100) NOT NULL,
  request_hash VARCHAR(64) NOT NULL,
  ticket_version BIGINT NOT NULL,
  caption VARCHAR(500) NOT NULL,
  filename VARCHAR(200) NOT NULL,
  bytes_count INT NOT NULL,
  sha256 VARCHAR(64) NOT NULL,
  content MEDIUMBLOB NOT NULL,
  created_at TIMESTAMP(6) NOT NULL,
  CONSTRAINT fk_support_evidence_ticket FOREIGN KEY (tenant_id, ticket_id) REFERENCES support_tickets(tenant_id, id),
  CONSTRAINT uq_support_evidence_request UNIQUE (tenant_id, ticket_id, actor_id, request_key),
  CONSTRAINT ck_support_evidence_bytes CHECK (bytes_count > 0),
  CONSTRAINT ck_support_evidence_version CHECK (ticket_version >= 0)
);
CREATE INDEX idx_support_evidence_list ON support_ticket_evidence (tenant_id, ticket_id, id);
