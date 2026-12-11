ALTER TABLE zone
  ADD COLUMN status_command_key VARCHAR(160),
  ADD COLUMN status_command_task_id BIGINT;
