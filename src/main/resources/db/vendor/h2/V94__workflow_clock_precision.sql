ALTER TABLE workflow_tasks ALTER COLUMN started_at TIMESTAMP(6) NULL;
ALTER TABLE workflow_tasks ALTER COLUMN escalated_at TIMESTAMP(6) NULL;
ALTER TABLE workflow_instances ALTER COLUMN deadline_at TIMESTAMP(6) NULL;
