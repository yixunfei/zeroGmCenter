ALTER TABLE redeem_claims ADD COLUMN operation_id VARCHAR(36);
ALTER TABLE redeem_claims ADD COLUMN delivery_binding_stamp VARCHAR(128);
ALTER TABLE redeem_claims ADD COLUMN dispatched_at TIMESTAMP NULL;
ALTER TABLE redeem_claims ADD COLUMN game_receipt_reference VARCHAR(160);
ALTER TABLE redeem_claims ADD COLUMN settled_at TIMESTAMP NULL;
CREATE UNIQUE INDEX uq_redeem_claim_operation ON redeem_claims(operation_id);
