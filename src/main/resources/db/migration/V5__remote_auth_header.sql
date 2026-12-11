ALTER TABLE remote_connections ADD COLUMN auth_header VARCHAR(100) DEFAULT 'X-API-Key';
