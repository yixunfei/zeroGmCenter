ALTER TABLE admin_mfa_factors ADD COLUMN last_accepted_counter BIGINT;
ALTER TABLE refresh_tokens ADD COLUMN mfa_verified_at TIMESTAMP NULL;
