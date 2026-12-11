ALTER TABLE workflow_instances ADD COLUMN failure_class VARCHAR(30);
ALTER TABLE workflow_instances ADD COLUMN last_error VARCHAR(2000);
ALTER TABLE workflow_instances ADD COLUMN result VARCHAR(2000);
