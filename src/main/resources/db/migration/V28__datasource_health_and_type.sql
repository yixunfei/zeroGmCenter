ALTER TABLE data_sources ADD COLUMN database_type VARCHAR(32);
ALTER TABLE data_sources ADD COLUMN last_tested_at TIMESTAMP;
ALTER TABLE data_sources ADD COLUMN last_test_success BOOLEAN;
ALTER TABLE data_sources ADD COLUMN last_test_error VARCHAR(500);
UPDATE data_sources SET database_type='MYSQL' WHERE source_type='SQL_READONLY' AND database_type IS NULL;
