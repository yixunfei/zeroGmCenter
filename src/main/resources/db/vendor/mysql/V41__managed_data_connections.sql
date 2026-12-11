ALTER TABLE data_sources ADD COLUMN connection_options LONGTEXT;
ALTER TABLE data_sources ADD COLUMN encrypted_password LONGTEXT;
ALTER TABLE data_sources ADD COLUMN config_version BIGINT NOT NULL DEFAULT 0;
