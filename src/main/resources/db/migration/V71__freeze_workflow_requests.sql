ALTER TABLE workflow_instances ADD COLUMN definition_hash VARCHAR(64);
ALTER TABLE workflow_instances ADD COLUMN request_hash VARCHAR(64);
ALTER TABLE workflow_instances ADD COLUMN game_id BIGINT;
ALTER TABLE workflow_instances ADD COLUMN environment_id BIGINT;
ALTER TABLE workflow_instances ADD COLUMN zone_id BIGINT;
