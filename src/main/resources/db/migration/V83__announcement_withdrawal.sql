ALTER TABLE announcement ADD COLUMN withdrawal_destination VARCHAR(64) NULL;
ALTER TABLE announcement ADD COLUMN withdrawal_operation_id VARCHAR(36) NULL;
ALTER TABLE announcement ADD COLUMN withdrawal_started_at TIMESTAMP NULL;
ALTER TABLE announcement ADD COLUMN withdrawal_status VARCHAR(30) NULL;
CREATE UNIQUE INDEX uq_announcement_withdrawal_operation ON announcement(withdrawal_operation_id);
CREATE INDEX idx_announcement_withdrawal_pending ON announcement(withdrawal_status, withdrawal_started_at, id);
