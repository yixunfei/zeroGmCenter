
## 主题与品牌

每个租户拥有独立的品牌配置和不可变修订历史。支持安全的品牌名称、Logo/Favicon 资产引用、颜色 Token、字体、密度、登录页标题/副标题和导航键。

管理接口：

- `GET /api/branding`：读取当前租户已发布主题
- `GET /api/admin/tenant/branding`：读取已发布主题
- `PUT /api/admin/tenant/branding/draft`：保存草稿，可使用 `baseRevision` 做并发控制
- `GET /api/admin/tenant/branding/revisions`：读取修订历史
- `GET /api/admin/tenant/branding/diff?from=1&to=2`：查看字段差异
- `POST /api/admin/tenant/branding/revisions/{revision}/publish`：发布修订
- `POST /api/admin/tenant/branding/revisions/{revision}/rollback`：从历史修订创建新草稿

主题校验拒绝脚本、HTML、任意 CSS、`javascript:`/`data:` URL、非法颜色、非法字体、非法密度和未注册导航键。品牌资产只能使用相对 `/assets/` 路径或 HTTPS URL。主题权限独立于普通配置权限：`branding:read`、`branding:write`、`branding:release`。
