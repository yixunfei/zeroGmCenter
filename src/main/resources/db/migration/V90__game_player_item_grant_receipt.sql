ALTER TABLE game_environments ADD COLUMN player_item_grant_receipt_binding_id BIGINT;
ALTER TABLE operation_tasks ADD COLUMN item_grant_receipt_stamp VARCHAR(64);
