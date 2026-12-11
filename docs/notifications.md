# Notification configuration

Operational notifications are disabled by default. Enable them with `NOTIFICATION_ENABLED=true` and configure one or both destinations:

- `NOTIFICATION_WEBHOOK_URL`: HTTPS/HTTP webhook endpoint
- `NOTIFICATION_IM_URL`: IM-compatible webhook endpoint (uses the same adapter)

All destinations are validated by the existing `RemoteUrlPolicy`, including SSRF protection. Requests use the shared remote client, timeout/retry policy, HMAC signing when `remote.signing-secret` is set, and an `X-Idempotency-Key`. Notification payloads truncate text and redact common secret fields. Duplicate operational events are suppressed in-process by event key.

Events include failed operations, final mail dispatch failures, and failed remote connection tests. Administrators can send a test with `POST /api/admin/notifications/test`:

```json
{"type":"WEBHOOK","subject":"test","detail":"notification channel is working"}
```
