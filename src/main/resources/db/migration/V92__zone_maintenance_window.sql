ALTER TABLE zone ADD COLUMN maintenance_starts_at TIMESTAMP NULL;
ALTER TABLE zone ADD COLUMN maintenance_ends_at TIMESTAMP NULL;
ALTER TABLE zone ADD COLUMN maintenance_zone_id VARCHAR(80);
