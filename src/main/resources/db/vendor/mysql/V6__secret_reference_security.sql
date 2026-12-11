ALTER TABLE secret_references ADD COLUMN reference VARCHAR(255);
ALTER TABLE secret_references MODIFY COLUMN secret_key VARCHAR(255) NULL;
-- Existing ENV rows retain legacy secret_key for one-way compatibility; new writes use reference.
