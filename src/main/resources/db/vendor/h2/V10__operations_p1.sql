-- P1 operations lifecycle and redeem batch fields
ALTER TABLE mail ADD COLUMN scheduled_at TIMESTAMP NULL;
ALTER TABLE announcement ADD COLUMN publish_at TIMESTAMP NULL;
ALTER TABLE announcement ADD COLUMN unpublished_at TIMESTAMP NULL;
ALTER TABLE redeem_code ADD COLUMN batch_id BIGINT NULL;
ALTER TABLE redeem_code ADD COLUMN redeemed BOOLEAN NOT NULL DEFAULT FALSE;
CREATE TABLE IF NOT EXISTS redeem_code_batches (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(200) NOT NULL, quantity INT NOT NULL, reward_json VARCHAR(4000), expires_at TIMESTAMP NULL, status VARCHAR(30) NOT NULL DEFAULT 'ENABLED', idempotency_key VARCHAR(100) UNIQUE);
CREATE INDEX idx_redeem_code_batch_id ON redeem_code(batch_id);
