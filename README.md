# zeroGmCenter

[English](README.en.md)

玩家说奖励没到账时，客服想先看角色和资产，运营要找到发奖任务，审批人关心发给谁、发多少。zeroGmCenter 把这些步骤放进同一个游戏运营后台（GM 后台）。你可以只接一款游戏，也可以让多个项目共用账号、审批、数据查询和审计。前端使用 React 和 TypeScript，后端使用 Java 17 和 Spring Boot。

## 它能帮团队做什么

| 使用场景 | 实际操作 |
| --- | --- |
| 单游戏客服查单 | 选中游戏和区服，查询角色、资产与操作记录，从记录打开对应任务，核对状态和回执。客服可以只获得查询权限。 |
| 活动运营发奖 | 运营预览目标和奖励，提交受控命令或发奖批次。需要审批的任务通过后派发到游戏服务。请求断线后可以回查原批次，减少重复发奖。邮件、公告和兑换码也有各自的管理入口。 |
| 多游戏共用 GM | 让各项目保留自己的协议，通过 HTTP 接口接入管理台。按游戏、环境、渠道或区服配置范围和路由，团队可复用操作页面，审批和审计仍能定位到具体对象。 |
| 数据自助和周报 | 管理员把表、集合或索引映射为业务数据集，配置字段名称、脱敏和授权。运营选择日期与区服，分组统计，保存查询，生成图表并放进看板。共享查询后，每位同事仍按自己的权限读取。 |
| 作为共享运营中台 | 平台团队维护租户、品牌、角色、插件目录和审批流程，项目团队按需启用模块。客服工单、其他团队的查询模板和 GM 命令可以在同一入口协作。 |

**接入游戏。** 先从角色查询这样的只读接口开始，再接发奖、邮件或公告。写操作需要游戏端实现相应的鉴权、幂等和回执协议。例如定时公告发布后，网关回显原操作 ID 和发布状态，供运营核对。可用操作取决于已配置的游戏接口。[运营流程](docs/operations.md)

**扩展工作台。** 已有接口可以从 OpenAPI 描述导入并检查映射。低代码页面可组织表单、查询与操作，插件用带版本的 manifest 声明模块、依赖和权限。平台按租户安装、升级或停用插件，执行时继续检查宿主权限。[插件契约](docs/plugins.md)

**接入业务数据。** 支持 MySQL、TimescaleDB、ClickHouse、MongoDB 和 Elasticsearch，也可把已登记的 HTTP 资源映射成数据集。先用只读账号预览数据，再开放筛选、聚合、保存查询或导出。HTTP 的完整导出需要来源提供可核验的分页结束标记。审批、撤权和文件保留期适用于导出链路。

## 选一种方式启动

以下命令从仓库根目录执行，需要 Docker Compose v2 或更新版本。用 Python 3 生成独立密码和数据源加密密钥。文件已存在时命令会停止，请保留原文件。Windows 也可用 `py -3`。

```sh
python deploy/local/make-env.py .env.local
```

**想先看看界面。** 启动单容器，前后端同源，平台数据保存在内存 H2 中。应用重启会清空平台数据。

```sh
docker compose --env-file .env.local -f compose.quick.yaml up -d --build
```

**想保留数据，和一个游戏联调。** 启动完整本地环境。MySQL 8.4 只对 Compose 网络开放。一次性安装进程执行 Flyway 迁移和授权，应用使用单独的运行账号。数据库和应用文件各有一个持久卷。

```sh
docker compose --env-file .env.local -f compose.local.yaml up -d --build
docker compose --env-file .env.local -f compose.local.yaml ps -a
```

打开 [本地后台](http://127.0.0.1:8080)，用 `admin` 和私有文件 `.env.local` 中的 `GM_ADMIN_PASSWORD` 登录。可先创建游戏，再登记数据源或接入第一个 GM 接口。两个方案默认共用 8080 端口；同时运行时请给第二套环境设置不同的 `GM_PORT`。游戏端接口由项目方提供。

- 本地健康检查见 [服务状态](http://127.0.0.1:8080/actuator/health)。启动异常时，在同一条 Compose 命令中将 `up -d --build` 换成 `logs --tail=100`，持久版可单独看 `logs migrate`。
- 持久版首次登录成功后，将 `GM_BOOTSTRAP_ADMIN=false` 加入环境文件，再运行 `up -d`。备份数据库、应用文件卷和原环境密钥。日常停止用对应 Compose 文件执行 `down`，保留两个卷。
- 如需访问内网业务数据源，可在确认可访问的目标后设置 `GM_ALLOW_PRIVATE=true` 并重建应用。完整本地环境使用回环 HTTP；对外部署请配置 HTTPS、生产 profile、密钥管理和备份。[私有部署](docs/private-deployment.md) · [Helm Chart](deploy/helm/gm-web)

**已有 Java 和 Node 构建环境。** 安装 Java 17、Maven 3.9、Node 22.12+ 和 npm，即可用本机缓存构建轻量运行镜像。以下路径适合有 JRE 镜像、希望在宿主机完成编译的团队。两种 Compose 配置均可使用该镜像。

```sh
npm ci
npm run build
mvn -DskipTests package
docker build -f Dockerfile.local -t zerogmcenter:local .
docker compose --env-file .env.local -f compose.local.yaml up -d --no-build
```

开发时可运行 `npm run dev` 启动 Vite，或使用 `bash scripts/start-dev.sh` / `scripts\start-dev.bat` 同时启动前后端。前端与脚本检查用 `npm run check`，后端测试用 `mvn test`。需要随镜像交付 SBOM 和第三方声明时使用根目录的多阶段 Dockerfile。[第三方组件说明](scripts/release/NOTICE.md)

项目采用 [MIT 许可证](LICENSE)。
