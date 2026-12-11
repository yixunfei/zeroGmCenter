CREATE TABLE dataset_dashboards (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, game_id BIGINT NOT NULL, owner_id BIGINT NOT NULL,
  name VARCHAR(160) NOT NULL, description VARCHAR(500), visibility VARCHAR(8) NOT NULL, team_id BIGINT,
  version BIGINT NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL,
  CONSTRAINT uq_dashboard_tenant_game_name UNIQUE (tenant_id, game_id, name)
);
CREATE TABLE dataset_dashboard_cards (
  id BIGINT AUTO_INCREMENT PRIMARY KEY, tenant_id BIGINT NOT NULL, dashboard_id BIGINT NOT NULL,
  question_id BIGINT NOT NULL, question_version BIGINT NOT NULL, title VARCHAR(160) NOT NULL,
  params_json VARCHAR(2000), stamp_json VARCHAR(2000),
  view VARCHAR(8) NOT NULL, group_field VARCHAR(100), metric_field VARCHAR(100),
  position INT NOT NULL, updated_by BIGINT NOT NULL, updated_at TIMESTAMP NOT NULL,
  CONSTRAINT uq_dashboard_card_position UNIQUE (tenant_id, dashboard_id, position),
  CONSTRAINT fk_card_dashboard FOREIGN KEY (dashboard_id) REFERENCES dataset_dashboards(id) ON DELETE CASCADE
);
-- No fk_card_question on purpose: deleting a referenced question must be blocked by the service
-- (question references endpoint) rather than silently cascading into dashboard content.
-- No users(id) foreign key: accounts are disabled rather than deleted in this deployment.
-- question_version pins the query definition the card was validated against; the stored stamp
-- pins the dataset/route/connection versions of the merged request so refresh detects drift.
