# Lifecycle commands

Lifecycle operations are accepted synchronously as commands and executed asynchronously through the outbox. The command row is the durable source of truth; `OutboxWorker.processOnce()` drains pending work in tests and operators do not need timing-based waits.

## Covered resources

- **Configuration**: `POST /api/admin/config/{kind}/{id}/publish`, plus rollback and canary commands. Page/API revisions remain tenant-scoped and publishing is performed by the command executor.
- **Theme**: save a tenant branding draft, then `POST /api/admin/tenant/branding/revisions/{revision}/publish`. Branding commands carry the tenant and revision and publish only that tenant's theme.
- **Plugin**: `POST /api/plugins/install`, followed by enable/disable/upgrade/uninstall commands. Installation validates the catalog version before changing tenant state.

Each accepted operation creates a `lifecycle_commands` row and an outbox envelope. Supply an `Idempotency-Key` to make retries safe. Repeating the same key with the same resource, action, and payload returns the original command. Reusing it for a different request returns HTTP 409 (`IDEMPOTENCY_CONFLICT`).

## Query and failure handling

`GET /api/workflows/commands` and `GET /api/workflows/commands/{id}` use the tenant from the verified JWT. A command belonging to another tenant is not disclosed. The same tenant boundary applies to resource execution and revision lookups.

Commands can be retried when they are `FAILED` or `RETRY_WAIT`. A failed, retry-exhausted, or running command may be moved to `MANUAL_REVIEW` with `POST /api/workflows/commands/{id}/manual-review`. An operator can then invoke `POST /api/workflows/commands/{id}/compensate`; this records `COMPENSATED`, `compensationState=COMPLETED`, and an audit event. These transitions are idempotent where applicable.

## Test strategy

`src/test/java/com/gmweb/LifecycleCommandE2ETest.java` is a real `@SpringBootTest`/`MockMvc` test. It exercises configuration, theme, and plugin enqueue-to-execution flows, idempotent replay and conflict, cross-tenant query rejection, and manual-review/compensation. It drains the outbox deterministically with `OutboxWorker.processOnce()` and intentionally uses no `sleep` or polling.
