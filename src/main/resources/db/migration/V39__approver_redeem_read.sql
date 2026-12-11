-- Approvers need read-only access to the redeem-code management page and lifecycle stats/export.
INSERT INTO role_permissions(role_id, permission_id)
SELECT r.id,p.id FROM roles r CROSS JOIN permissions p
WHERE r.role_key='APPROVER' AND p.permission_key='redeem:manage'
  AND NOT EXISTS (SELECT 1 FROM role_permissions x WHERE x.role_id=r.id AND x.permission_id=p.id);
