# New Game Onboarding (under one business day)

1. Create the tenant through `/api/admin/platform/tenant`, set timezone, locale, currency, data region and plan.
2. Create the game (`gameKey`, package/platform metadata) and the `dev`, `staging`, and `prod` environments.
3. Configure a tenant-scoped secret reference and a remote connection; never paste a credential into a resource body.
4. Create a connector binding for the environment and run its health check.
5. Import the standard domain package (`core.players`, `core.assets`, `core.mail`, `core.announcements`, `core.regions`) with `dryRun=true`, review conflicts and then apply it.
6. Publish query and command definitions only after schema/reference validation; high-risk commands must declare preview and approval.
7. Verify field policies (PII/financial masking), quotas, MFA/SSO policy, notification templates, OpenTelemetry metrics and audit access.
8. Run the smoke checklist: login, tenant/game/environment scope, player query, preview, approval, worker execution, export expiry, rollback and cross-tenant denial.

All changes produce an audit event and resource/version snapshot. Production publication is approval-gated and can be rolled back to the previous active snapshot.
