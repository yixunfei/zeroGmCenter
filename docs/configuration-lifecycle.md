
## 动态配置版本治理

动态 API、数据源、模块绑定和页面保存时会生成不可变修订快照。修订记录包含租户、资源类型/ID、序号、内容哈希、阶段和灰度比例，历史快照不会被后续保存覆盖。

管理接口：

- `GET /api/admin/config/{kind}/{id}/revisions`：查看当前租户的修订历史
- `GET /api/admin/config/{kind}/{id}/diff?from=1&to=2`：查看脱敏字段差异
- `POST /api/admin/config/{kind}/{id}/rollback/{revision}`：从历史修订创建新的草稿
- `POST /api/admin/config/{kind}/{id}/canary?revision=2&percent=10`：设置修订灰度比例（0-100）

API 与页面发布会创建带 `PUBLISHED` 阶段的快照；回滚不修改历史，而是生成新的草稿并留下审计记录。所有修订查询均按当前 JWT 租户隔离。
## SQL_READONLY data sources

A `SQL_READONLY` source uses `databaseUrl`, optional `databaseUsername`, and an ENV `passwordSecretReferenceId`; credentials are resolved only at execution time. `configJson` contains a single named-parameter SELECT plus `tableWhitelist`, `columnWhitelist`, `queryTimeoutSeconds`, `maxRows`, and `maxBytes`. Comments, semicolons, write/DDL keywords, non-whitelisted tables/columns, and string-concatenated values are rejected. Results are returned as `{ "rows": [...] }`. Existing `HTTP_JSON` sources remain unchanged.
