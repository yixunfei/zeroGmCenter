ALTER TABLE zone ADD COLUMN login_command_key VARCHAR(160);
ALTER TABLE zone ADD COLUMN login_command_task_id BIGINT;
ALTER TABLE zone ADD COLUMN desired_login_open BOOLEAN;
ALTER TABLE zone ADD COLUMN login_sync_status VARCHAR(30);
