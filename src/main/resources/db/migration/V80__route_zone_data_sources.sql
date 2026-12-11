-- Retain the original columns as the pre-upgrade record for existing installations.
INSERT INTO data_source_routes
    (tenant_id, data_source_id, game_id, environment_id, zone_id, route_key, purpose, role, priority)
SELECT z.tenant_id, z.primary_data_source_id, z.game_id, z.environment_id, z.id,
       CONCAT('zone-server-binding:', z.id), 'ZONE_SERVER_BINDING', 'PRIMARY', 0
FROM zone z
JOIN data_sources source ON source.id = z.primary_data_source_id AND source.tenant_id = z.tenant_id;

INSERT INTO data_source_routes
    (tenant_id, data_source_id, game_id, environment_id, zone_id, route_key, purpose, role, priority)
SELECT z.tenant_id, z.backup_data_source_id, z.game_id, z.environment_id, z.id,
       CONCAT('zone-server-binding:', z.id), 'ZONE_SERVER_BINDING', 'BACKUP', 1
FROM zone z
JOIN data_sources source ON source.id = z.backup_data_source_id AND source.tenant_id = z.tenant_id;
