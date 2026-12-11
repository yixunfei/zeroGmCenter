CREATE TABLE operation_approvals (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  operation_kind VARCHAR(100) NOT NULL,
  request_payload VARCHAR(10000) NOT NULL,
  idempotency_key VARCHAR(200) NOT NULL UNIQUE,
  submitter_name VARCHAR(100) NOT NULL,
  status VARCHAR(30) NOT NULL DEFAULT 'PENDING',
  approver_name VARCHAR(100),
  decision_reason VARCHAR(2000),
  result_message VARCHAR(2000),
  operation_id VARCHAR(200),
  target_count INT NOT NULL DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  decided_at TIMESTAMP NULL,
  executed_at TIMESTAMP NULL
);
CREATE INDEX ix_operation_approvals_status ON operation_approvals(status);
