ALTER TABLE workflow_instances ADD COLUMN command_requester_id BIGINT;
ALTER TABLE workflow_tasks ADD COLUMN command_task_id BIGINT;
ALTER TABLE workflow_tasks ADD COLUMN command_plan_hash VARCHAR(64);
CREATE UNIQUE INDEX uq_workflow_command_task ON workflow_tasks(command_task_id);
CREATE INDEX idx_workflow_command_progress ON workflow_instances(status, id);
