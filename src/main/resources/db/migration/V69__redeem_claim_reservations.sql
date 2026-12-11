ALTER TABLE redeem_code_batches ADD COLUMN game_environment_id BIGINT;
ALTER TABLE redeem_code_batches ADD COLUMN max_uses_per_player INT NOT NULL DEFAULT 1;
ALTER TABLE redeem_code ADD COLUMN reserved_count INT NOT NULL DEFAULT 0;

CREATE TABLE redeem_claims (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  game_id BIGINT NOT NULL,
  environment_id BIGINT NOT NULL,
  batch_id BIGINT NOT NULL,
  code_id BIGINT NOT NULL,
  player_ref VARCHAR(128) NOT NULL,
  player_key VARCHAR(64) NOT NULL,
  request_key_hash VARCHAR(64) NOT NULL,
  request_hash VARCHAR(64) NOT NULL,
  reward_key VARCHAR(160) NOT NULL,
  reward_version VARCHAR(60) NOT NULL,
  status VARCHAR(24) NOT NULL,
  created_at TIMESTAMP NOT NULL,
  CONSTRAINT uq_redeem_claim_request UNIQUE (tenant_id, environment_id, request_key_hash)
);
CREATE INDEX idx_redeem_claim_player ON redeem_claims(tenant_id, code_id, player_key, status);
CREATE INDEX idx_redeem_claim_dispatch ON redeem_claims(status, id);
