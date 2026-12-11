ALTER TABLE export_jobs ADD COLUMN approval_valid_until TIMESTAMP(6) NULL;
ALTER TABLE export_jobs ADD COLUMN approval_expired_at TIMESTAMP(6) NULL;
