ALTER TABLE remote_connections ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE secret_references ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE operation_tasks ADD COLUMN command_destination_stamp VARCHAR(64);
