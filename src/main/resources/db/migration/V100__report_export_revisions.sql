CREATE TABLE dataset_question_retirements (
  tenant_id BIGINT NOT NULL,
  question_id BIGINT NOT NULL,
  game_id BIGINT NOT NULL,
  owner_id BIGINT NOT NULL,
  visibility VARCHAR(20) NOT NULL,
  team_id BIGINT,
  PRIMARY KEY (tenant_id, question_id)
);

ALTER TABLE dataset_execution_jobs
  ADD COLUMN retained_question_revision BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX idx_dataset_schedule_question ON dataset_schedules(tenant_id, question_id, enabled);
