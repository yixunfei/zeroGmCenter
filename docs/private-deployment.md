# 私有部署

## 构建和离线交付

在待交付的提交上使用 Docker BuildKit 构建。三个基础镜像通过摘要固定，npm 使用锁定的依赖树。私有镜像站可通过 `NODE_IMAGE`、`MAVEN_IMAGE` 和 `JRE_IMAGE` 构建参数传入同一摘要的地址。

```bash
docker buildx build --load --platform linux/amd64 \
  --build-arg SOURCE_REVISION="$(git rev-parse HEAD)" -t gmweb:release .
python scripts/release/bundle.py gmweb:release ./gmweb-release
```

打包需要 Python 3.11 或更新版本。交付目录包含镜像归档、前后端 CycloneDX SBOM、第三方许可和声明档案、镜像标识及来源提交记录。校验文件发布前应检查齐全并随包保留。交付的许可范围见 [第三方组件资料](../scripts/release/NOTICE.md)。

```bash
cd gmweb-release
sha256sum -c SHA256SUMS
docker load --input gmweb-image.tar
# 使用 manifest.json 中的 imageId 恢复所需标签
docker tag "<imageId>" gmweb:release
```

单容器可使用受限的环境文件启动，HTTP 仅绑定到本机代理可达的端口。

```bash
docker run -d --name gmweb --restart unless-stopped -p 127.0.0.1:8080:8080 \
  --env-file /secure/gmweb.env --mount type=volume,source=gmweb-data,target=/app/data gmweb:release
```

集群部署从私有仓库推送结果获取镜像清单摘要，在 Helm 的 `image.repository` 和 `image.digest` 配置镜像。离线集群先将目标平台镜像导入可访问的集群仓库。升级前保留原部署清单及备份，确认目标版本的数据库迁移顺序。出现无法兼容旧代码的迁移时，按恢复手册还原到隔离库和目录并核验后切换。

## 部署配置检查

在密钥管理系统准备生产变量，并将它们注入应用容器和配置检查进程。使用限权的 MySQL 运行账号，迁移完成后撤下安装账号。安全部署顺序、初始化管理员及密钥格式见 [数据平台运维](data-platform-operations.md#mysql-v57-部署步骤)。

| 变量 | 用途 |
| --- | --- |
| `SPRING_PROFILES_ACTIVE=prod` | 启用生产配置 |
| `PROD_DATABASE_URL`、`PROD_DATABASE_USERNAME`、`PROD_DATABASE_PASSWORD` | 平台库及运行账号 |
| `SPRING_FLYWAY_USER`、`SPRING_FLYWAY_PASSWORD` | 从空库或旧版本迁移时的安装账号 |
| `JWT_SECRET`、`REMOTE_SIGNING_SECRET` | 登录和远程签名用的独立密钥 |
| `APP_DATA_PLATFORM_ENCRYPTION_KEY` | 用于数据源凭据的 32 字节 Base64 密钥，恢复时使用与备份一致的值 |
| `EXPORT_APPROVAL_RULES_VERSION` | 生效的已批准规则版本 |
| `BOOTSTRAP_ADMIN_ENABLED=true`、`BOOTSTRAP_ADMIN_USERNAME`、`BOOTSTRAP_ADMIN_PASSWORD` | 仅首次从空库启动时显式注入，创建后撤下 |

用已注入部署变量的环境运行。文件模式请使用访问受限的环境文件。

```bash
node scripts/release/check-config.mjs
node --env-file=/secure/gmweb.env scripts/release/check-config.mjs
```

检查会按变量名汇报配置问题，输出中省略变量值。实际服务启动后还要确认 MySQL、Redis 和所选存储端点能够连接。首次核验可用 `WORKER_SCHEDULING_ENABLED=false` 暂停定时任务，完成环境核验后再恢复常态调度。

每个应用副本默认可同时处理 8 个非空看板刷新。可用 `APP_DASHBOARD_MAX_INFLIGHT_REFRESHES` 设置 1–64。达到上限时，新的非空看板刷新返回可重试的 HTTP 409，错误码为 `DASHBOARD_BUSY`。卡片工作线程数由 `APP_DASHBOARD_REFRESH_CONCURRENCY` 控制。

## TLS、存储和健康

- 通过运维管理的 HTTPS 反向代理或集群入口暴露服务，转发页面与同源 `/api`。应用 Service 留在内部。数据库连接使用受信任证书和主机名验证。启用 OIDC 时，按 [运营请求契约](operations.md#企业单点登录) 配置浏览器可访问的回调和握手会话路由。
- 单容器挂载持久卷到 `/app/data`，确保 UID/GID `10001` 可写。多副本使用可跨节点访问的私有导出卷，传入 `datasetExports.existingClaim`，并按 [数据平台运维](data-platform-operations.md) 验证共享锁和原子移动。对象存储、数据库和 Redis 由部署环境提供。
- 确认 `/actuator/health/readiness`、`/actuator/health/liveness` 与管理员登录。生产探针和监控留在受限网络，按现有监控配置采集 `/actuator/prometheus`。演练恢复前暂停工作，按 [恢复手册](../scripts/runbooks/backup-restore.md) 复验持久数据及密钥。
