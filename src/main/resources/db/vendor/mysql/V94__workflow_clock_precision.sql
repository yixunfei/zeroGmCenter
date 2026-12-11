-- Keep the actual activation boundary and recorded escalation/deadline at microsecond precision.
-- Existing whole-second instants and NULL values retain their original meaning.
ALTER TABLE workflow_tasks MODIFY COLUMN started_at TIMESTAMP(6) NULL;
ALTER TABLE workflow_tasks MODIFY COLUMN escalated_at TIMESTAMP(6) NULL;
ALTER TABLE workflow_instances MODIFY COLUMN deadline_at TIMESTAMP(6) NULL;
