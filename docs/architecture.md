# 系统架构

## 1. 总体边界

GM Web 由三个运行边界组成：React + TypeScript 管理前端、Java 17/Spring Boot 3.x API 服务，以及 MySQL/H2 数据库。浏览器只访问 API，不直接访问数据库或游戏服务。H2 profile 用于本地快速验证；MySQL profile 用于共享环境和生产。

```text
Browser (React/Vite)
        | HTTPS + JWT + traceId
        v
Spring Boot API (/api)
  common | security | tenant | user | operations | audit | config
        |                         |
        v                         v
   H2/MySQL              RemoteHttpClient -> allowlisted game services
```

## 2. 后端模块

- `common`：统一 `code/message/data/traceId` 响应、分页、错误处理、请求上下文。
- `security`：JWT、密码哈希、角色/权限、CORS/CSRF 策略、登录限流；所有写接口默认拒绝，显式授予权限。
- `tenant`：租户与成员模型、JWT tenant claim、请求级 TenantContext；业务查询必须带 tenant_id，客户端 `X-Tenant` 不具备切换权限。
- `user`：玩家查询和受控状态变更；禁止把内部管理接口暴露为玩家端接口。
- `analytics`：玩家事件、支付交易和漏斗事实按 tenant_id 隔离，统计查询在数据库层先按租户和时间范围筛选；写入时校验玩家属于当前租户。
- `operations`：邮件、公告、兑换码、分区和数据修改；高风险动作支持预览、确认和幂等键。
- `remote`：统一 `WebClient` 客户端、连接/读取超时、有限指数退避、签名/鉴权头、JSON 编解码、响应体上限、错误映射和脱敏日志。业务 gateway 不应自行创建 HTTP 客户端。
- `audit`：写操作记录操作者、角色、目标、动作、结果、traceId、IP、时间和脱敏摘要；审计表只追加，查询单独授权。
- `config`：数据源、Flyway、OpenAPI、Actuator、Jackson、CORS 与环境变量绑定。

## 3. 请求与远程调用链路

1. 前端 API client 附加 JWT 和客户端生成的 traceId。
2. Spring Security 验证 token、角色和细粒度权限，控制器校验输入和幂等键。
3. 服务层写入业务任务/状态，并在同一业务事务中写审计事件；外部副作用通过 outbox 或可重试任务执行。
4. `RemoteHttpClient` 只允许配置的 base URL，附加签名、超时和 correlation id；只对明确可重试的网络错误/5xx 重试，禁止盲目重试非幂等操作。
5. 响应映射为统一业务错误；日志只记录 URL 模板、状态、耗时和脱敏摘要，不记录 token、密码、完整 payload。

## 4. 数据与一致性

建议表包括管理员、角色、权限、用户角色、玩家账户、分区、公告、邮件任务、兑换码批次/码、运营操作记录和审计日志。Flyway 迁移需同时兼容 H2/MySQL，避免数据库专属语法；生产使用 MySQL 事务、索引、连接池和备份。

批量任务采用 `PENDING/RUNNING/SUCCEEDED/PARTIAL_FAILED/FAILED` 状态和任务级幂等键。涉及发奖、封禁、数据修改的操作先 dry-run 返回影响范围，再由有权限的操作者确认。

## 5. 前端与运营安全

前端提供路由/按钮级权限、分页筛选、错误态、危险操作二次确认和审计提示。权限是后端最终裁决，前端隐藏按钮不能代替服务端鉴权。

生产部署建议：TLS 终止于受管反向代理；API 和数据库放私网；远程服务采用 DNS/IP allowlist；配置放 Secret Manager；限制 Actuator 暴露；对登录、批量接口和导出接口限流；审计日志集中存储并告警异常行为。

## 6. 威胁与控制

- SSRF：禁止用户提供任意 URL，只使用服务端 allowlist/base URL。
- 重放与重复发奖：幂等键、请求签名、过期时间和服务端唯一约束。
- 越权：RBAC + 资源范围校验 + 审计查询权限。
- 敏感信息泄漏：字段级脱敏、生产日志过滤、加密传输与密钥轮换。
- 误操作：dry-run、影响范围预览、二次确认、批量上限和可回滚任务。
- 数据丢失：MySQL 备份、恢复演练、迁移版本管理和删除操作软删除优先。
