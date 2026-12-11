-- Roadmap 4.7: workflow node semantics, countersign, timeout escalation and proxy approval.

ALTER TABLE workflow_tasks ADD COLUMN approvers_json VARCHAR(2000);
ALTER TABLE workflow_tasks ADD COLUMN approvals_required INT NOT NULL DEFAULT 1;
ALTER TABLE workflow_tasks ADD COLUMN approvals_received INT NOT NULL DEFAULT 0;
ALTER TABLE workflow_tasks ADD COLUMN decisions_json VARCHAR(4000);
ALTER TABLE workflow_tasks ADD COLUMN assignee_team_id BIGINT;
ALTER TABLE workflow_tasks ADD COLUMN escalate_after_seconds INT;
ALTER TABLE workflow_tasks ADD COLUMN escalated_at TIMESTAMP NULL;
ALTER TABLE workflow_tasks ADD COLUMN escalate_to_role VARCHAR(80);
ALTER TABLE workflow_tasks ADD COLUMN proxy_for VARCHAR(100);
ALTER TABLE workflow_tasks ADD COLUMN max_execution_seconds INT;
ALTER TABLE workflow_tasks ADD COLUMN started_at TIMESTAMP NULL;
ALTER TABLE workflow_tasks ADD COLUMN finished_at TIMESTAMP NULL;
ALTER TABLE workflow_tasks ADD COLUMN input_json VARCHAR(4000);
ALTER TABLE workflow_tasks ADD COLUMN output_json VARCHAR(4000);

ALTER TABLE workflow_definitions ADD COLUMN published_version INT;
ALTER TABLE workflow_definitions ADD COLUMN definition_hash VARCHAR(64);
ALTER TABLE workflow_instances ADD COLUMN definition_version INT NOT NULL DEFAULT 1;
ALTER TABLE workflow_instances ADD COLUMN variables_json VARCHAR(8000);
ALTER TABLE workflow_instances ADD COLUMN deadline_at TIMESTAMP NULL;

ALTER TABLE notification_channels ADD COLUMN channel_name VARCHAR(120);
ALTER TABLE notification_channels ADD COLUMN secret_reference_id BIGINT;
ALTER TABLE notification_channels ADD COLUMN template_json VARCHAR(4000);
ALTER TABLE notification_channels ADD COLUMN locale VARCHAR(20) NOT NULL DEFAULT 'en';
ALTER TABLE notification_channels ADD COLUMN last_delivery_at TIMESTAMP NULL;
ALTER TABLE notification_channels ADD COLUMN last_failure VARCHAR(500);

CREATE TABLE notification_templates (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  template_key VARCHAR(120) NOT NULL,
  channel_type VARCHAR(20) NOT NULL,
  locale VARCHAR(20) NOT NULL DEFAULT 'en',
  subject VARCHAR(300),
  body VARCHAR(8000) NOT NULL,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uq_notification_template UNIQUE (tenant_id, template_key, channel_type, locale),
  CONSTRAINT fk_notification_template_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE CASCADE
);

INSERT INTO permissions(permission_key,resource,action,description) VALUES
 ('platform:read','platform','read','Read tenant, game and environment configuration'),
 ('platform:write','platform','write','Manage tenant, game and environment configuration'),
 ('resource:read','resource','read','Read resource definitions'),
 ('resource:write','resource','write','Edit resource definitions'),
 ('resource:release','resource','release','Publish, rollback and retire resource definitions'),
 ('query:read','query','read','Run and read query definitions'),
 ('query:manage','query','manage','Create and publish query definitions'),
 ('command:read','command','read','Read command definitions and tasks'),
 ('command:manage','command','manage','Create and publish command definitions'),
 ('command:submit','command','submit','Submit commands for execution'),
 ('command:approve','command','approve','Approve high-risk commands'),
 ('export:request','export','request','Request asynchronous exports'),
 ('export:approve','export','approve','Approve exports that exceed the threshold'),
 ('export:download','export','download','Download export results'),
 ('players:export','players','export','Export player data'),
 ('field:policy','field','policy','Manage field classification and masking policy'),
 ('field:decrypt','field','decrypt','Request unmasking of a sensitive field'),
 ('field:decrypt:approve','field','decrypt_approve','Approve unmasking of a sensitive field'),
 ('mfa:manage','mfa','manage','Manage administrator multi-factor authentication'),
 ('sso:manage','sso','manage','Manage SSO, OIDC and SCIM configuration'),
 ('connector:read','connector','read','Read connector bindings'),
 ('connector:manage','connector','manage','Manage connector bindings and health'),
 ('connector:invoke','connector','invoke','Invoke a connector worker'),
 ('billing:read','billing','read','Read plans, entitlements, usage and licenses'),
 ('billing:manage','billing','manage','Manage plans, entitlements and licenses'),
 ('anomaly:read','anomaly','read','Read anomaly detection signals');

INSERT INTO role_permissions(role_id, permission_id)
 SELECT r.id, p.id FROM roles r JOIN permissions p ON p.permission_key IN (
   'platform:read','platform:write','resource:read','resource:write','resource:release',
   'query:read','query:manage','command:read','command:manage','command:submit','command:approve',
   'export:request','export:approve','export:download','players:export',
   'field:policy','field:decrypt','field:decrypt:approve','mfa:manage','sso:manage',
   'connector:read','connector:manage','connector:invoke','billing:read','billing:manage','anomaly:read')
 WHERE r.role_key='ADMIN';

INSERT INTO role_permissions(role_id, permission_id)
 SELECT r.id, p.id FROM roles r JOIN permissions p ON p.permission_key IN (
   'platform:read','resource:read','query:read','command:read','command:submit',
   'export:request','export:download','connector:read','connector:invoke','anomaly:read')
 WHERE r.role_key='OPERATOR';

INSERT INTO role_permissions(role_id, permission_id)
 SELECT r.id, p.id FROM roles r JOIN permissions p ON p.permission_key IN (
   'platform:read','resource:read','query:read','command:read','export:download','connector:read')
 WHERE r.role_key='VIEWER';

INSERT INTO role_permissions(role_id, permission_id)
 SELECT r.id, p.id FROM roles r JOIN permissions p ON p.permission_key IN (
   'platform:read','resource:read','query:read','command:read','command:approve',
   'export:approve','field:decrypt:approve','connector:read')
 WHERE r.role_key='APPROVER';

INSERT INTO notification_templates(tenant_id, template_key, channel_type, locale, subject, body)
 SELECT id, 'COMMAND_FAILED', 'WEBHOOK', 'en', 'Command failed', '{"commandKey":"{commandKey}","taskId":"{taskId}","error":"{error}"}' FROM tenants;
INSERT INTO notification_templates(tenant_id, template_key, channel_type, locale, subject, body)
 SELECT id, 'APPROVAL_PENDING', 'WEBHOOK', 'en', 'Approval pending', '{"taskId":"{taskId}","submitter":"{submitter}","riskLevel":"{riskLevel}"}' FROM tenants

;
