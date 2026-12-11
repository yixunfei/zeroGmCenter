# GM Web Backup and Restore Runbook

## Backup (RPO < 15 minutes)

1. Pause write traffic and scheduled workers at the recovery point when coordinating a database and artifact snapshot. Use the configured backup account and schema with `mysqldump --login-path=gmweb-backup --single-transaction --routines --triggers --hex-blob --set-gtid-purged=OFF "$GM_PLATFORM_DB"`. Stream the SQL into the backup job's encryption step.
2. Encrypt the dump with the platform KMS before uploading to the object store. Keep the encryption key outside the database and record the backup checksum in the change ticket.
3. Export object-store manifests for `exports/`, diagnostic bundles and license artifacts. Object-store versioning and retention must be enabled.
4. Verify the backup by restoring it into an isolated MySQL instance and running `mvn -Dspring.profiles.active=staging test` plus `flyway validate`.

## Restore (RTO < 1 hour)

1. Put the tenant in `READ_ONLY` through `/api/admin/platform/tenant/state` and announce the maintenance window.
2. Stop API writes and workers; retain the last known task/outbox snapshot.
3. Provision an empty schema and a dedicated application account for the recovery instance. Verify the backup checksum, then stream the decrypted SQL into `mysql --login-path=gmweb-restore "$GM_RESTORE_DB"`. Provision grants for the configured Flyway runtime and legacy routine definer before startup.
4. Restore object-store version references or the private artifact directory. Inject the recovered data encryption key independently of the SQL backup. Start recovery replicas with `WORKER_SCHEDULING_ENABLED=false`, `BOOTSTRAP_ADMIN_ENABLED=false` and `DEMO_DATA_ENABLED=false`.
5. Route staging traffic to the restored instance, validate `/actuator/health/readiness`, tenant isolation, queued task recovery and connector health.
6. Switch the service endpoint using a canary (10%), observe error rate/latency/queue lag for 15 minutes, then complete the rollout.
7. Record the disposition of queued, running and uncertain operations. Return the tenant to `ACTIVE` and restart with worker scheduling enabled after accepting the recovery checks. Record RPO/RTO, checksum and operator in the audit ledger.

Verify a fresh sign-in, read-only source connections, scoped data queries, an existing authorized export download and audit continuity before promotion. The worker switch pauses application timers until the next process start. Keep recovery traffic scoped to the test or maintenance network during the drill.

## Isolated Docker drill

Run `node scripts/runbooks/qa-restore.mjs <fixture.json>` against a local fixture with a loopback MySQL port and the five seeded test connectors. Supply `localFixture: true`, the test `mysqlContainer` name, and absolute paths for `directory`, `rootPasswordFile`, `connectionsFile`, `elasticAdminPasswordFile` and the packaged `jar`. The connection list uses the same fixtures as `npm run qa:r1-sources` and should reflect the current Docker port mappings. Store the work directory on the local Docker test storage.

The drill creates distinct source and recovery schemas, runtime accounts and export directories. It records the encrypted SQL backup checksum and private artifact checksums in `manifest.json`. Retain the key files separately from the backup in a real installation. The drill records the source cutoff and measures recovery through the validation of credentials, query results, byte-identical export downloads, a paused schedule, an intact audit entry and a pending outbox event. `report.json` carries the measured times and verification results. The test measurement represents the isolated fixture size and host.

## Upgrade and rollback

Run `mvn flyway:validate` and the migration smoke suite before changing the image. Use Helm `--atomic --wait` for a rollback-safe release. Never roll back the application without checking whether a newer migration is backward compatible.
