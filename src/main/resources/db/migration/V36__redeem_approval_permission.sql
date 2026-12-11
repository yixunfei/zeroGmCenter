INSERT INTO permissions(permission_key,resource,action,description)
SELECT 'redeem:approve','redeem','approve','Approve or reject redeem-code batches'
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE permission_key='redeem:approve');
INSERT INTO role_permissions(role_id, permission_id)
SELECT r.id,p.id FROM roles r CROSS JOIN permissions p
WHERE r.role_key IN ('ADMIN','APPROVER') AND p.permission_key='redeem:approve'
  AND NOT EXISTS (SELECT 1 FROM role_permissions x WHERE x.role_id=r.id AND x.permission_id=p.id);
