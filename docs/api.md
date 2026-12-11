# API 约定与运营接口

Base URL：`/api`。除登录外请求携带 `Authorization: Bearer <JWT>`，客户端会自动附加 `X-Trace-Id`。运营请求的字段、预览和提交流程详见 [`operations.md`](./operations.md)。响应统一为：

```json
{"code":"OK","message":"success","data":{},"traceId":"01J..."}
```

分页数据为 `{ "items": [], "total": 0, "page": 1, "pageSize": 20 }`。错误使用稳定业务码（如 `AUTH_REQUIRED`、`FORBIDDEN`、`VALIDATION_ERROR`、`IDEMPOTENCY_CONFLICT`），不要把堆栈返回客户端。

## 认证与当前用户

### `POST /auth/login`

权限：公开，但必须限流、验证码/锁定策略可配置。

```json
{"username":"admin@example.local","password":"change-me"}
```

成功返回短生命周期 access token；生产建议 MFA、刷新 token 轮换和设备/会话撤销。`GET /auth/me` 返回用户、角色、权限和数据范围。

## 玩家

- `GET /players?page=1&pageSize=20&keyword=...&status=ACTIVE`：`player:read`。
- `GET /players/{id}`：`player:read`，按数据范围校验。
- `POST /players/{id}/status`：`player:status:write`，需要 `X-Idempotency-Key`，请求示例：`{"status":"BANNED","reason":"...","confirm":true}`。

封禁/解封属于高风险写操作：先用预览或 dry-run 检查目标，再确认执行；响应应返回操作任务 ID。

## 邮件与公告

- `GET /operations/mails`：`operation:mail:read`。
- `POST /operations/mails/preview`：`operation:mail:write`，只计算目标数量和校验奖励，不产生副作用。
- `POST /operations/mails`：`operation:mail:write`，需要幂等键和 `confirm=true`；写入发送任务后异步调用远程服务。
- `GET/PUT /operations/announcements`：分别需要 `operation:announcement:read/write`；支持 region、开始/结束时间、发布/下线，发布是可审计写操作。

示例：

```json
{
  "title":"版本维护公告",
  "content":"请于 22:00 前下线。",
  "regionIds":["asia-1"],
  "publishAt":"2026-09-11T22:00:00Z",
  "expireAt":"2026-09-12T02:00:00Z",
  "confirm":true
}
```

## 兑换码与分区

- `GET/POST /operations/redeem-codes/batches`：`operation:redeem:read/write`；创建批次必须指定数量、奖励、过期时间和幂等键；导出接口需单独权限并脱敏/限次。
- `GET/POST/PUT /operations/regions`：`operation:region:read/write`；分区下线前检查在线玩家和任务，所有变更审计。

## 受控数据修改

### `POST /operations/data-mutations`

权限：`operation:data:write`，仅允许服务端定义的 mutation type，禁止透传任意 SQL/脚本。必须 `X-Idempotency-Key`，高风险动作要求 dry-run 后确认。

```json
{
  "mutationType":"GRANT_ITEM",
  "targetPlayerIds":["p-1001"],
  "payload":{"itemId":"sword-1","quantity":1},
  "dryRun":false,
  "confirm":true,
  "reason":"客服补发"
}
```

服务端应返回 taskId、影响数量和状态；远程超时不得直接重复发奖，使用任务查询或幂等键恢复。

## 审计与仪表盘

- `GET /audit-logs`：`audit:read`，支持 actor、action、target、result、时间范围和 traceId 筛选；敏感字段永不返回。
- `GET /dashboard/summary`：`dashboard:read`，返回玩家/任务/失败率等聚合，不返回不必要的个人敏感数据。

每次写操作至少记录操作者、角色、目标、动作、请求摘要（脱敏）、结果、traceId、来源 IP、时间和失败原因。审计接口本身也应记录访问事件。

## 远程 HTTP 约束

业务服务不得接受前端传入的远程 URL。使用服务端配置的 `REMOTE_API_BASE_URL` 和 allowlist；设置连接/读取超时、响应体上限和有限重试。仅 GET 或明确幂等请求可自动重试；POST 发奖依赖幂等键/签名。token、签名密钥和奖励 payload 中的敏感字段不得写日志。

## 通用安全要求

所有参数服务端校验；错误不泄露 SQL、堆栈或远程凭据；生产强制 HTTPS、CORS 白名单、管理员 MFA、速率限制和最小权限。CSRF 策略须与 token 存储方式匹配：Cookie 模式启用 CSRF 防护，Authorization header 模式禁止把 token 放 localStorage（优先内存/安全 Cookie）。
