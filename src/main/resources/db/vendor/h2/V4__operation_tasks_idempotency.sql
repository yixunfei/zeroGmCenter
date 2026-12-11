CREATE TABLE operation_tasks (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  operation_kind VARCHAR(100) NOT NULL,
  status VARCHAR(30) NOT NULL DEFAULT 'PENDING',
  idempotency_key VARCHAR(200),
  operator_name VARCHAR(100),
  target_count INT NOT NULL DEFAULT 0,
  operation_id VARCHAR(200),
  result_message VARCHAR(2000),
  request_payload VARCHAR(10000),
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_operation_task_idem UNIQUE (idempotency_key)
);
CREATE INDEX ix_operation_tasks_status ON operation_tasks(status);
CREATE TABLE idempotency_records (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  idempotency_key VARCHAR(200) NOT NULL UNIQUE,
  operation_kind VARCHAR(100) NOT NULL,
  request_hash VARCHAR(128) NOT NULL,
  operation_id VARCHAR(200),
  status VARCHAR(30) NOT NULL,
  target_count INT NOT NULL DEFAULT 0,
  result_message VARCHAR(2000),
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
