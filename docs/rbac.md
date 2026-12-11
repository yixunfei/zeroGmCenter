# 细粒度权限与资源范围

系统使用 `permissions → roles → role_permissions → tenant_members → member_role_assignments → resource_scopes` 解析授权。V16 迁移保留旧的 `users.role` 与 JWT `role` 字段兼容现有客户端，但服务端授权通过当前租户成员的启用角色分配和权限字典校验。

主要权限键：

- 配置：`config:read`、`config:write`、`config:release`
- 敏感连接：`secret:rotate`、`connection:test`
- 执行：`module:execute`、`datasource:execute`、`sdk:execute`
- 数据：`players:read`、`players:write`、`analytics:read`、`analytics:write`、`payments:write`
- 审计与看板：`audit:read`、`dashboard:read`
- 用户与运营：`users:read`、`users:manage`、`operations:read`、`operations:submit`、`operations:approve`、`operations:execute`

内置角色权限：

- `ADMIN`：全量权限
- `OPERATOR`：运营提交、配置读取、分析读取、玩家读取及受控模块/数据源/SDK执行
- `VIEWER`：只读运营、配置、分析、玩家、审计和看板
- `APPROVER`：审批读取/决策及审计读取

资源范围以租户级 `TENANT/*` scope 起步，可扩展为 `REGION`、`ZONE`、`MODULE` 和 `RESOURCE`。授权拒绝返回 `403`，且不会依赖前端隐藏按钮作为安全边界。

## 新链导出审批值核阅

审批详情使用同租户、启用的成员、角色分配、角色、权限和资源范围。非申请人的 `export:approve` 权限必须由同一条覆盖任务的角色分配承载，才可查看冻结过滤值原文。

| `resource_scopes.scope_type` | `scope_key` | 匹配事实 |
| --- | --- | --- |
| `TENANT` | `*` | 同租户审批任务 |
| `GAME` | 游戏 ID | 任务行的游戏，冻结数据集必须属于该游戏 |
| `ENVIRONMENT` | 环境 ID | 冻结查询显式选中的环境 |
| `ZONE` | 区服 ID | 冻结查询显式选中的区服 |

窄范围键使用正整数的十进制文本，例如 `42`。已选环境和区服必须启用，归属关系须与冻结任务一致。仅选区服的任务可匹配区服授权，环境授权需要任务显式选中该环境。请求头、列表筛选和 `scope_value` 不参与原文核阅。

通过现有 RBAC 配置登记 `resource_scopes`，并在 `member_role_assignments` 中将其关联到成员和包含 `export:approve` 的角色。部署沿用现有角色配置，无需迁移或自动发放授权。配置窄范围时同时核对该成员已有的全租户分配。多个范围同时覆盖时，详情返回覆盖最广的类别。

待审列表继续提供同租户元数据。裁决使用现行 `export:approve` 权限及原有自审、状态和指纹检查。详情中的 `valuesVisible`、`valueScope` 和 `valueScopeReason` 只描述本次过滤值核阅结果。
