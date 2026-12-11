ALTER TABLE data_sources ADD COLUMN connection_options VARCHAR(4000);
ALTER TABLE data_sources ADD COLUMN encrypted_password VARCHAR(4000);
ALTER TABLE data_sources ADD COLUMN config_version BIGINT NOT NULL DEFAULT 0;
