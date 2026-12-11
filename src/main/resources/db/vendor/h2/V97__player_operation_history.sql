CREATE ALIAS GM_PLAYER_TARGET_DIGEST DETERMINISTIC FOR "com.gmweb.service.PlayerOperationTarget.fromRequest";

ALTER TABLE operation_tasks ADD COLUMN player_target_digest CHAR(64) GENERATED ALWAYS AS (
  CASE WHEN game_id IS NOT NULL AND environment_id IS NOT NULL AND zone_id IS NULL
    THEN GM_PLAYER_TARGET_DIGEST(executor_kind, request_payload)
  END
);

CREATE INDEX ix_player_operation_history
  ON operation_tasks(tenant_id, game_id, environment_id, player_target_digest, id);
