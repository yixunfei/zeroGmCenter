CREATE TABLE player_item_grant_batches (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  game_id BIGINT NOT NULL,
  environment_id BIGINT NOT NULL,
  submitter VARCHAR(100) NOT NULL,
  idempotency_key VARCHAR(160) NOT NULL,
  request_hash VARCHAR(64) NOT NULL,
  created_at TIMESTAMP(6) NOT NULL,
  CONSTRAINT uk_item_grant_batch_key UNIQUE (tenant_id, idempotency_key)
);

ALTER TABLE operation_tasks ADD COLUMN item_grant_batch_id BIGINT;
ALTER TABLE operation_tasks ADD COLUMN item_grant_previous_task_id BIGINT;
ALTER TABLE operation_tasks ADD CONSTRAINT fk_item_grant_task_batch
  FOREIGN KEY (item_grant_batch_id) REFERENCES player_item_grant_batches(id);
ALTER TABLE operation_tasks ADD CONSTRAINT uk_item_grant_task_retry
  UNIQUE (tenant_id, item_grant_previous_task_id);
CREATE INDEX ix_item_grant_batch_tasks ON operation_tasks(tenant_id, item_grant_batch_id, id);
