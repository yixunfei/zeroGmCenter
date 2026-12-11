# 插件契约与生命周期

平台插件以受控 manifest 形式注册，不执行任意服务器端代码或动态加载类。插件目录由 manifest、不可变版本、依赖和权限声明组成；租户只管理自己的安装状态与模块注册。

## 生命周期

```text
INSTALLED -> ENABLED -> DISABLED -> UNINSTALLED
```

支持安装幂等、启用、停用、升级和卸载。已发布版本不可覆盖，安装和升级均保留 `plugin_install_events` 事件。启用前必须通过宿主 `plugin:manage` 权限；模块执行仍需要宿主 `plugin:execute` 权限和当前租户边界。

## 安全边界

- `pluginKey` 使用小写字母、数字、点和连字符。
- 版本使用严格 SemVer。
- artifact 只允许受信任 registry HTTPS 地址，并要求 SHA-256 digest。
- manifest 只接受 JSON 元数据、模块声明和能力字段，禁止脚本、HTML、classpath、可执行入口和路径穿越字段。
- 插件声明权限必须使用 `plugin:{pluginKey}:...` 命名空间，不能自动绕过宿主 RBAC。
- 安装、模块和事件均按租户隔离；跨租户 installation/moduleKey 访问统一拒绝。

## API

- `GET /api/plugins/catalog`
- `GET /api/plugins/installations`
- `POST /api/plugins/install?pluginKey=...&version=...`
- `POST /api/plugins/installations/{id}/enable`
- `POST /api/plugins/installations/{id}/disable`
- `POST /api/plugins/installations/{id}/upgrade?version=...`
- `POST /api/plugins/installations/{id}/uninstall`
- `GET /api/plugins/modules/{moduleKey}`

现有动态 API、数据源、页面和模块执行器仍是实际能力提供者；插件模块注册只保存受控元数据，避免插件包获得任意服务器代码执行能力。
