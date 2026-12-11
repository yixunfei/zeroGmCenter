# zeroGmCenter

[English](README.en.md)

zeroGmCenter 是面向多款游戏的开源运营中台。平台统一管理账号、权限、审批和审计，各游戏沿用自己的服务接口与数据结构，通过配置接入同一套 GM 工作台。团队可以从单款游戏开始，在接入后续项目时复用已有页面、操作流程和报表。

## 平台能力与适用场景

| 场景 | 平台提供的能力 |
| --- | --- |
| 单游戏快速上线 | Docker Compose 提供单容器 H2 体验和 MySQL 持久化两种启动方式。后台内置角色查询、邮件、公告、兑换码和工单模块，涉及游戏服务的操作通过项目配置的接口执行。 |
| 多游戏统一运营 | 按游戏、环境、渠道和区服配置接口路由与数据范围。平台团队统一维护租户、角色和审批流程，项目团队在各自的授权范围内使用共用工具。 |
| 自定义工作台 | 用表单、表格和操作按钮搭建页面，绑定已登记的接口或已保存的查询。页面发布后，可在当前游戏与环境中查看数据、执行获准的操作。 |
| 自助报表与数据分析 | 将业务表、集合或索引映射为数据集，配置字段名称、脱敏和访问权限。在授权范围内筛选数据、分组聚合，将查询保存为报表视图，或将图表加入看板。 |
| 项目扩展 | 从 OpenAPI 描述导入接口并核对字段映射。可复用模块通过带版本的插件清单声明依赖和权限，按租户安装、升级或停用。 |

数据分析支持 MySQL、TimescaleDB、ClickHouse、MongoDB 和 Elasticsearch。已登记的 HTTP GET 接口也可作为数据集供页面读取，完整导出要求来源能明确标记末页。共享查询按使用者当前权限执行，导出受审批和文件保留策略约束。[数据接入与查询](docs/data-platform-operations.md) · [页面与操作契约](docs/operations.md) · [插件扩展](docs/plugins.md)

## 快速开始

以下命令从仓库根目录执行，需要 Docker Compose v2 或更新版本。用 Python 3 生成独立密码和数据源加密密钥。文件已存在时命令会停止，请保留原文件。Windows 也可用 `py -3`。

```sh
python deploy/local/make-env.py .env.local
```

### 用 H2 体验后台

启动单容器，前后端同源，平台数据保存在内存 H2 中。应用重启会清空平台数据。

```sh
docker compose --env-file .env.local -f compose.quick.yaml up -d --build
```

### 用 MySQL 保留数据

启动完整本地环境。MySQL 8.4 只对 Compose 网络开放。一次性安装进程执行 Flyway 迁移和授权，应用使用单独的运行账号。数据库和应用文件各有一个持久卷。

```sh
docker compose --env-file .env.local -f compose.local.yaml up -d --build
docker compose --env-file .env.local -f compose.local.yaml ps -a
```

### 首次登录

打开 [本地后台](http://127.0.0.1:8080)，用 `admin` 和私有文件 `.env.local` 中的 `GM_ADMIN_PASSWORD` 登录。默认关闭演示数据。可先创建游戏，再登记数据源或接入第一个 GM 接口。两个方案默认共用 8080 端口；同时运行时请给第二套环境设置不同的 `GM_PORT`。游戏端接口由项目方提供。

- 本地健康检查见 [服务状态](http://127.0.0.1:8080/actuator/health)。启动异常时，在同一条 Compose 命令中将 `up -d --build` 换成 `logs --tail=100`，持久版可单独看 `logs migrate`。
- 持久版首次登录成功后，将 `GM_BOOTSTRAP_ADMIN=false` 加入环境文件，再运行 `up -d`。备份数据库、应用文件卷和原环境密钥。日常停止用对应 Compose 文件执行 `down`，保留两个卷。
- 如需访问内网业务数据源，可在确认可访问的目标后设置 `GM_ALLOW_PRIVATE=true` 并重建应用。完整本地环境使用回环 HTTP；对外部署请配置 HTTPS、生产 profile、密钥管理和备份。[私有部署](docs/private-deployment.md) · [Helm Chart](deploy/helm/gm-web)

## 架构与开发

React 19 和 TypeScript 前端通过 Spring Boot 3.3 API 访问后台。后端负责校验租户和角色权限，将平台记录保存到 H2 或 MySQL，并调用已配置的游戏网关。报表所用的业务数据源单独接入。[系统架构](docs/architecture.md) · [角色与权限](docs/rbac.md) · [数据平台](docs/data-platform-operations.md)

| 目录 | 内容 |
| --- | --- |
| [src/](src/) | React 入口、页面、API 客户端和前端测试 |
| [src/main/](src/main/) · [src/test/](src/test/) | Java 服务、配置、数据库迁移和后端测试 |
| [deploy/](deploy/) · [scripts/](scripts/) | 部署文件、开发脚本和发布工具 |

开发环境需要 JDK 17、Maven 3.9+、Node.js 22.12+ 和 npm。在仓库根目录执行以下命令，安装依赖并启动前后端。

```sh
npm ci
npm run dev:all
```

前端使用 `npm run check` 检查类型、运行前端和脚本测试，并校验代码风格与格式。后端使用 `mvn test` 运行测试。

### 在宿主机上构建镜像

如果希望复用本机的编译缓存，可以在宿主机编译前后端，再与 JRE 一起打包。启动 Compose 前，先按快速开始中的步骤生成 `.env.local`。

```sh
npm ci
npm run build
mvn -DskipTests package
docker build -f Dockerfile.local -t zerogmcenter:local .
docker compose --env-file .env.local -f compose.local.yaml up -d --no-build
```

需要随镜像交付 SBOM 和第三方组件说明时，使用根目录的 [Dockerfile](Dockerfile)。[第三方组件说明](scripts/release/NOTICE.md) · [MIT 许可证](LICENSE)
