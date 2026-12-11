ALTER TABLE operation_tasks ADD COLUMN zone_id BIGINT;
ALTER TABLE operation_tasks ADD COLUMN executor_kind VARCHAR(40);
ALTER TABLE operation_tasks ADD COLUMN command_review_summary TEXT;
