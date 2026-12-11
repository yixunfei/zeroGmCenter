CREATE INDEX idx_player_events_account_history ON player_events(tenant_id, player_id, event_time, id);
CREATE INDEX idx_payment_transactions_account_history ON payment_transactions(tenant_id, player_id, transaction_time, id);

INSERT INTO permissions(permission_key, resource, action, description)
VALUES ('payments:read', 'payments', 'read', 'Read individual player payment records');

INSERT INTO role_permissions(role_id, permission_id)
SELECT roles.id, permissions.id FROM roles JOIN permissions ON permissions.permission_key = 'payments:read'
WHERE roles.role_key = 'ADMIN' AND roles.tenant_id IS NULL;
