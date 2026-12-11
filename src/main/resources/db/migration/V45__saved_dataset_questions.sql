CREATE TABLE dataset_questions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL, game_id BIGINT NOT NULL, dataset_id BIGINT NOT NULL, owner_id BIGINT NOT NULL,
  name VARCHAR(160) NOT NULL, description VARCHAR(500), visibility VARCHAR(20) NOT NULL,
  team_id BIGINT, definition_json TEXT NOT NULL, stamp_json VARCHAR(2000) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL,
  CONSTRAINT fk_question_dataset FOREIGN KEY (dataset_id) REFERENCES logical_datasets(id),
  CONSTRAINT fk_question_owner FOREIGN KEY (owner_id) REFERENCES users(id),
  CONSTRAINT fk_question_team FOREIGN KEY (team_id) REFERENCES teams(id),
  CONSTRAINT fk_question_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id)
);
CREATE INDEX idx_question_catalog ON dataset_questions(tenant_id, game_id, updated_at, id);
CREATE TABLE dataset_question_favorites (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, question_id BIGINT NOT NULL, user_id BIGINT NOT NULL,
  CONSTRAINT uq_question_favorite UNIQUE (tenant_id, question_id, user_id),
  CONSTRAINT fk_favorite_question FOREIGN KEY (question_id) REFERENCES dataset_questions(id) ON DELETE CASCADE,
  CONSTRAINT fk_favorite_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);
