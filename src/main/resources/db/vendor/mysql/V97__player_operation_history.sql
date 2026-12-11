ALTER TABLE operation_tasks
  ADD COLUMN player_target_digest CHAR(64) GENERATED ALWAYS AS (
    CASE WHEN game_id IS NOT NULL AND environment_id IS NOT NULL AND zone_id IS NULL
      AND executor_kind IN ('PLAYER_STATUS','PLAYER_CHAT','PLAYER_KICK','PLAYER_ITEM_GRANT')
      AND JSON_VALID(request_payload) THEN
        CASE WHEN JSON_TYPE(JSON_EXTRACT(request_payload,'$.characterId')) = 'STRING'
          AND OCTET_LENGTH(CONVERT(JSON_UNQUOTE(JSON_EXTRACT(request_payload,'$.characterId')) USING utf16))
            BETWEEN 2 AND 200
          THEN SHA2(CONVERT(JSON_UNQUOTE(JSON_EXTRACT(request_payload,'$.characterId')) USING utf8mb4), 256)
        END
    END
  ) VIRTUAL,
  ADD INDEX ix_player_operation_history (tenant_id, game_id, environment_id, player_target_digest, id);
