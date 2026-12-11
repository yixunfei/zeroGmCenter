INSERT INTO permissions(permission_key,resource,action,description)
SELECT 'redeem:manage','redeem','manage','Create, preview and manage redeem-code batches'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE permission_key='redeem:manage');
INSERT INTO role_permissions(role_id,permission_id)
SELECT r.id,p.id FROM roles r CROSS JOIN permissions p
WHERE r.role_key IN ('ADMIN','OPERATOR') AND p.permission_key='redeem:manage'
  AND NOT EXISTS (SELECT 1 FROM role_permissions x WHERE x.role_id=r.id AND x.permission_id=p.id);
DELETE FROM role_permissions WHERE role_id IN (SELECT id FROM roles WHERE role_key='OPERATOR')
  AND permission_id IN (SELECT id FROM permissions WHERE permission_key='config:write');
