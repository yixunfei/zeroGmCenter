CREATE TABLE dataset_question_visualizations (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, question_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL, view VARCHAR(8) NOT NULL, group_field VARCHAR(100), metric_field VARCHAR(100),
  updated_by BIGINT NOT NULL, updated_at TIMESTAMP NOT NULL,
  CONSTRAINT uq_question_visualization UNIQUE (tenant_id, question_id, user_id),
  CONSTRAINT fk_visualization_question FOREIGN KEY (question_id) REFERENCES dataset_questions(id) ON DELETE CASCADE
);
-- user_id = 0 is the question-level shared contribution; user_id > 0 is that user's personal preference.
-- No users(id) foreign key on purpose: the shared row intentionally references no physical user, and
-- accounts are disabled rather than deleted in this deployment.
