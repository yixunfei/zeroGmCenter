ALTER TABLE data_sources ADD COLUMN database_url VARCHAR(1000);
ALTER TABLE data_sources ADD COLUMN database_username VARCHAR(255);
ALTER TABLE data_sources ADD COLUMN password_secret_reference_id BIGINT;
