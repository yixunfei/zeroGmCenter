ALTER TABLE lifecycle_commands ADD COLUMN workflow_instance_id BIGINT;
ALTER TABLE lifecycle_commands ADD CONSTRAINT fk_lifecycle_command_workflow
  FOREIGN KEY (workflow_instance_id) REFERENCES workflow_instances(id) ON DELETE SET NULL;
CREATE INDEX idx_lifecycle_command_workflow ON lifecycle_commands(workflow_instance_id);
