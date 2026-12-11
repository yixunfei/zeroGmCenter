ALTER TABLE game_environments ADD COLUMN player_status_receipt_binding_id BIGINT;
ALTER TABLE operation_tasks ADD COLUMN player_status_receipt_stamp VARCHAR(64);
