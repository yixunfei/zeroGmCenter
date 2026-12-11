import fs from 'node:fs';

/** Records observed container facts without exposing container environment or secret values. */
export function writeEnvironmentReport(root, project, workspace, run) {
  const ids = run('docker', ['ps', '-aq', '--filter', `label=com.docker.compose.project=${project}`])
    .split(/\s+/)
    .filter(Boolean);
  const containers = ids.length ? JSON.parse(run('docker', ['inspect', ...ids])) : [];
  const images = JSON.parse(fs.readFileSync(`${root}/images.json`, 'utf8'));
  const observed = containers.map((container) => ({
    service: container.Config.Labels['com.docker.compose.service'],
    status: container.State.Status,
    health: container.State.Health?.Status || 'no healthcheck',
    image: container.Config.Image,
    ports: container.NetworkSettings.Ports,
    mounts: container.Mounts.map(({ Type, Name, Source, Destination }) => ({ Type, Name, Source, Destination })),
  }));
  fs.writeFileSync(`${root}/observed-resources.json`, JSON.stringify(observed, null, 2));
  const table = observed.map((item) => {
    const ports = Object.entries(item.ports).flatMap(([target, bindings]) =>
      (bindings || []).map((binding) => `${binding.HostIp}:${binding.HostPort} → ${target}`),
    );
    return `| ${item.service} | ${item.status} / ${item.health} | ${ports.join('<br>')} | gm_reader | secrets/${item.service}_reader |`;
  });
  const archives = Object.entries(images).map(([service, image]) => {
    const file = `${process.env.GM_DOCKER_ROOT}/images/${service}/${image.digest.split(':').at(-1).slice(0, 16)}/image.tar`;
    return `- ${image.tag}\n  - digest: ${image.digest}\n  - 归档：${file}（${fs.existsSync(file) ? '已存在' : '缺失'}）`;
  });
  const mounts = observed.flatMap((item) =>
    item.mounts.map((mount) => `- ${item.service}: ${mount.Type} ${mount.Name || mount.Source} → ${mount.Destination}`),
  );
  const document = `# GM Web 本机五库验证环境

更新：${new Date().toISOString()}。工作区：${workspace}。Compose 项目：${project}。

## 服务与账户

| 服务 | 实际状态 | 回环端口 | 只读账户 | 凭据文件（相对本目录） |
| --- | --- | --- | --- | --- |
${table.join('\n')}

管理账户为 MySQL root、Mongo/ClickHouse/Timescale gm_admin、Elasticsearch elastic；凭据位于 secrets/<service>_admin。平台元数据库另用 gm_platform，凭据为 secrets/mysql_platform，连接信息见 platform-connection.json。

本地账户均为专用随机密码。凭据目录使用受限 NTFS ACL；此文档不包含明文凭据。PowerShell 可按需要用 Get-Content -LiteralPath '<绝对凭据路径>' 在本机读取。客户端描述见 connections.json（只包含密码文件引用）。

## 存储与挂载

运行镜像、日志和具名卷由当前 Docker 引擎管理。具名卷是该虚拟磁盘中的 Linux 数据，不是 Windows data 目录的直接映射。实际挂载快照见 observed-resources.json。

${mounts.join('\n')}

## 固定镜像与离线归档

${archives.join('\n')}

## 验证与生命周期

五库具有 players 夹具；MySQL 另有 players_s1。夹具包含跨项目/区服数据，以及 P2 的 425 条跨批次读取与原生聚合记录，应用只读账号不能修改夹具。真实驱动测试覆盖连接、发现、过滤、UTC 时间、预览、连续游标、425 个分组、空值及精确去重能力。MySQL 另有独立 p2_load_players 容量测试表。

在工作区执行 node scripts/data-platform/local-environment.mjs status 查看状态；report 刷新本文；start 启动已有环境；seed 幂等准备夹具；stop 停止并保留数据。配置文件为 ${root}/compose.json。不要使用 down -v 或全局 prune 清理此环境。
`;
  fs.writeFileSync(`${root}/ENVIRONMENT.md`, document);
  console.log(`Environment report: ${root}/ENVIRONMENT.md`);
}
