import { useEffect, useRef, useState } from 'react';
import { useNotice } from '../notifications';
import { hasPermission, useAuth } from '../auth';
import { useScope } from '../scope';
import { listAdmin } from '../adminApi';
import { listEnvironments, listGames, type PlatformEnvironment, type PlatformGame } from '../platformApi';
import {
  checkServerHealth,
  listCommandDefinitions,
  listServers,
  previewServerBindings,
  serverBindingLabels,
  saveServer,
  setServerOrder,
  setServerRecommended,
  setServerStatus,
  toggleServer,
  type CommandDefinition,
  type ServerBindingPlan,
  type ServerBindings,
} from '../enterpriseApi';
import { PageCommandConfirmation, type PageCommandRequest } from './PageCommandConfirmation';
import { ServerBindingPreview } from './ServerBindingPreview';
import { ServerImportPanel } from './ServerImportPanel';
import { ServerMaintenancePanel, serverMaintenanceLabel, type ServerMaintenanceTarget } from './ServerMaintenancePanel';

type Server = Record<string, any>;
type ServerChange = { server: Server; reason: string } & (
  | { kind: 'status'; next: string }
  | { kind: 'login'; next: boolean }
);
const blank: Server = {
  name: '',
  region: '',
  gameId: '',
  environmentId: '',
  status: 'OFFLINE',
  recommended: false,
  tags: '',
  sortOrder: 0,
  capacity: 0,
  onlineCount: 0,
  primaryDataSourceId: '',
  backupDataSourceId: '',
  primaryApiBindingId: '',
  backupApiBindingId: '',
  statusCommandKey: '',
  loginCommandKey: '',
  enabled: true,
};
const commandBindings = [
  { field: 'statusCommandKey', kind: 'ZONE_STATUS', label: '状态审批命令' },
  { field: 'loginCommandKey', kind: 'ZONE_LOGIN', label: '登录审批命令' },
] as const;
const labels: Record<string, string> = { ONLINE: '开服', MAINTENANCE: '维护', OFFLINE: '关服' };
const syncLabels: Record<string, string> = {
  NOT_CONFIGURED: '未配置探测',
  PENDING: '待远端确认',
  MATCHED: '已对账',
  DRIFTED: '状态有差异',
  PROBE_FAILED: '探测失败',
  APPLYING: '远端执行中',
  COMMAND_REJECTED: '远端拒绝变更',
  OUTCOME_UNKNOWN: '待探测并核对',
};
const healthLabels: Record<string, string> = { HEALTHY: '可读取', UNHEALTHY: '读取失败', UNKNOWN: '未知' };
const loginSyncLabels: Record<string, string> = {
  PENDING: '待探测确认',
  MATCHED: '已对账',
  DRIFTED: '与目标不一致',
  APPLYING: '远端执行中',
  COMMAND_REJECTED: '远端拒绝变更',
  OUTCOME_UNKNOWN: '待探测并核对任务',
  PROBE_UNKNOWN: '探测未确认登录状态',
};

function loginLabel(value: boolean | null | undefined) {
  return value == null ? '未知' : value ? '开放' : '关闭';
}

function changeLabel(change: ServerChange) {
  return change.kind === 'login' ? loginLabel(change.next) + '登录' : labels[change.next];
}

export function ServerManagementPage() {
  const notice = useNotice();
  const { user } = useAuth();
  const { gameId: scopeGame, environmentId: scopeEnvironment } = useScope();
  const [servers, setServers] = useState<Server[]>([]);
  const [games, setGames] = useState<PlatformGame[]>([]);
  const [environments, setEnvironments] = useState<PlatformEnvironment[]>([]);
  const [sources, setSources] = useState<Server[]>([]);
  const [bindings, setBindings] = useState<Server[]>([]);
  const [commands, setCommands] = useState<CommandDefinition[]>([]);
  const [change, setChange] = useState<ServerChange>();
  const [request, setRequest] = useState<PageCommandRequest>();
  const [form, setForm] = useState<Server>(blank);
  const [editing, setEditing] = useState<Server | null>(null);
  const [rebind, setRebind] = useState<{ id: number; payload: Record<string, unknown>; plan: ServerBindingPlan }>();
  const [busy, setBusy] = useState(false);
  const [filterGame, setFilterGame] = useState<number>();
  const [filterEnvironment, setFilterEnvironment] = useState<number>();
  const [showImport, setShowImport] = useState(false);
  const [maintenance, setMaintenance] = useState<ServerMaintenanceTarget>();
  const listRequest = useRef(0);
  const canReadCommands = !!user && hasPermission(user, 'command:read');
  const canCheckBindings = !!user && hasPermission(user, 'config:write') && hasPermission(user, 'datasource:execute');
  const canWriteConfig = !!user && hasPermission(user, 'config:write');
  const canSubmit = !!user && hasPermission(user, 'config:release') && hasPermission(user, 'command:submit');
  const canSubmitLogin = canSubmit && !!user && hasPermission(user, 'datasource:execute');
  const game = scopeGame ?? filterGame;
  const environment =
    scopeEnvironment ??
    (game === undefined || environments.some((item) => item.id === filterEnvironment && item.gameId === game)
      ? filterEnvironment
      : undefined);
  const importEnvironment = canWriteConfig
    ? environments.find((item) => item.id === environment && item.enabled !== false)
    : undefined;
  const load = async () => {
    const request = ++listRequest.current;
    try {
      const [ss, gg, ee, ds, bs, definitions] = await Promise.all([
        listServers(game, environment),
        listGames(),
        listEnvironments(),
        listAdmin('data-sources'),
        listAdmin('bindings'),
        canReadCommands ? listCommandDefinitions().catch(() => []) : Promise.resolve([]),
      ]);
      if (request !== listRequest.current) return;
      setServers(ss as Server[]);
      setGames(gg);
      setEnvironments(ee);
      setSources(ds as Server[]);
      setBindings(bs as Server[]);
      setCommands(
        definitions.filter(
          ({ executorKind, status }) =>
            status === 'PUBLISHED' && commandBindings.some(({ kind }) => kind === executorKind),
        ),
      );
    } catch (e) {
      if (request === listRequest.current) notice.error(e, '服务器管理加载失败');
    }
  };
  useEffect(() => {
    load();
    return () => {
      listRequest.current++;
    };
  }, [game, environment, canReadCommands]);
  useEffect(() => {
    setChange(undefined);
    setRequest(undefined);
    setRebind(undefined);
    setShowImport(false);
    setMaintenance(undefined);
  }, [game, environment, user?.username, user?.tenantId]);
  const set = (key: string, value: any) => setForm((current: Server) => ({ ...current, [key]: value }));
  const reset = () => {
    setRebind(undefined);
    setEditing(null);
    setForm({ ...blank, gameId: game || '', environmentId: environment || '' });
  };
  const edit = (server: Server) => {
    setRebind(undefined);
    setEditing(server);
    setForm({
      ...server,
      tags: Array.isArray(server.tags) ? server.tags.join(',') : server.tags || '',
      gameId: server.gameId || '',
      environmentId: server.environmentId || '',
      primaryDataSourceId: server.primaryDataSourceId || '',
      backupDataSourceId: server.backupDataSourceId || '',
      primaryApiBindingId: server.primaryApiBindingId || '',
      backupApiBindingId: server.backupApiBindingId || '',
      statusCommandKey: server.statusCommandKey || '',
      loginCommandKey: server.loginCommandKey || '',
    });
  };
  const bindingValues = (value: Server): ServerBindings =>
    Object.fromEntries(
      Object.keys(serverBindingLabels).map((key) => [key, value[key] ? Number(value[key]) : null]),
    ) as ServerBindings;
  const bindingName = (key: keyof ServerBindings, id: number | null) => {
    if (id === null) return '未绑定';
    const api = key === 'primaryApiBindingId' || key === 'backupApiBindingId';
    const item = (api ? bindings : sources).find((candidate) => Number(candidate.id) === id);
    return (api ? item?.moduleKey : item?.name) || `#${id}`;
  };
  const save = async (e: React.FormEvent) => {
    e.preventDefault();
    if (busy || rebind) return;
    setBusy(true);
    try {
      const next = bindingValues(form);
      const payload = {
        ...form,
        gameId: form.gameId || scopeGame || null,
        environmentId: form.environmentId || scopeEnvironment || null,
        sortOrder: Number(form.sortOrder),
        capacity: Number(form.capacity),
        onlineCount: Number(form.onlineCount),
        ...next,
        tags: String(form.tags || '')
          .split(',')
          .map((x: string) => x.trim())
          .filter(Boolean),
      };
      if (editing && JSON.stringify(next) !== JSON.stringify(bindingValues(editing))) {
        const plan = await previewServerBindings(editing.id, next);
        if (plan.version !== editing.version) throw new Error('区服配置已变更，请刷新列表后重新编辑');
        if (plan.changed) {
          setRebind({ id: editing.id, payload, plan });
          return;
        }
      }
      await saveServer(payload, editing?.id);
      notice.success(editing ? '服务器已更新' : '服务器已创建');
      reset();
      await load();
    } catch (e) {
      notice.error(e, '服务器保存失败');
    } finally {
      setBusy(false);
    }
  };
  const applyBinding = async () => {
    if (!rebind || busy) return;
    setBusy(true);
    try {
      await saveServer({ ...rebind.payload, version: rebind.plan.version }, rebind.id);
      notice.success('区服绑定已更新');
      reset();
      await load();
    } catch (error) {
      notice.error(error, '区服改绑失败');
      setRebind(undefined);
      await load();
    } finally {
      setBusy(false);
    }
  };
  const status = async (server: Server, next: string) => {
    if (server.statusCommandKey) {
      if (!commands.some(({ commandKey }) => commandKey === server.statusCommandKey)) {
        notice.error('区服状态审批命令不可用');
        return;
      }
      setChange({ kind: 'status', server, next, reason: '' });
      setRequest(undefined);
      return;
    }
    if (next === 'ONLINE' && !window.confirm('将期望状态设为开服，继续吗？')) return;
    try {
      await setServerStatus(server.id, next);
      notice.success(`期望状态已设为${labels[next]}`);
      await load();
    } catch (e) {
      notice.error(e, '状态变更失败');
    }
  };
  const changeCommand =
    change &&
    commands.find(
      ({ commandKey }) =>
        commandKey === change.server[change.kind === 'login' ? 'loginCommandKey' : 'statusCommandKey'],
    );
  const canConfirmChange = canReadCommands && (change?.kind === 'login' ? canSubmitLogin : canSubmit);
  const prepareChange = () => {
    if (!change || !changeCommand || !change.reason.trim() || !canConfirmChange) return;
    setRequest({
      key: changeCommand.commandKey,
      version: changeCommand.version,
      name: `${change.server.name} · ${changeLabel(change)}`,
      payload: {
        zoneId: change.server.id,
        zoneVersion: change.server.version,
        reason: change.reason.trim(),
        ...(change.kind === 'login'
          ? { expectedLoginOpen: !change.next, loginOpen: change.next }
          : { status: change.next }),
      },
      requestKey: crypto.randomUUID(),
    });
  };
  const health = async (id: number) => {
    try {
      const result: any = await checkServerHealth(id);
      const data = result.data ?? result;
      notice[data.ready ? 'success' : 'error'](
        data.ready ? '已读取远端区服状态' : syncLabels[data.syncStatus] || '区服探测失败',
      );
      await load();
    } catch (e) {
      notice.error(e, '健康检查失败');
    }
  };
  return (
    <>
      <div className="page-title">
        <div>
          <h1>服务器状态管理</h1>
          <p>管理区服期望状态、远端状态及主备 API 和数据源。</p>
        </div>
        <button className="outline" onClick={load}>
          刷新
        </button>
      </div>
      {request && canConfirmChange ? (
        <PageCommandConfirmation
          request={request}
          selectionChanged={
            change?.kind === 'login' &&
            !servers.some(({ id, version }) => id === change.server.id && version === change.server.version)
          }
          onClose={() => {
            setChange(undefined);
            setRequest(undefined);
            void load();
          }}
        />
      ) : (
        change &&
        canConfirmChange && (
          <section className="panel config-form" aria-label="区服变更申请">
            <h3>
              {change.server.name} · {changeLabel(change)}
            </h3>
            <label>
              变更原因
              <input
                value={change.reason}
                maxLength={500}
                onChange={(event) => setChange({ ...change, reason: event.target.value })}
              />
            </label>
            <div className="toolbar">
              <button
                type="button"
                className="primary"
                disabled={!change.reason.trim() || !changeCommand}
                onClick={prepareChange}
              >
                预览变更
              </button>
              <button type="button" className="outline" onClick={() => setChange(undefined)}>
                取消
              </button>
            </div>
          </section>
        )
      )}
      <div className="toolbar server-filters">
        <label>
          游戏
          <select
            value={game || ''}
            disabled={scopeGame !== undefined}
            onChange={(e) => {
              setFilterGame(e.target.value ? Number(e.target.value) : undefined);
              setFilterEnvironment(undefined);
            }}
          >
            <option value="">全部游戏</option>
            {games.map((game) => (
              <option key={game.id} value={game.id}>
                {game.name}
              </option>
            ))}
          </select>
        </label>
        <label>
          环境
          <select
            value={environment || ''}
            disabled={scopeEnvironment !== undefined}
            onChange={(e) => setFilterEnvironment(e.target.value ? Number(e.target.value) : undefined)}
          >
            <option value="">全部环境</option>
            {environments
              .filter((env) => !game || env.gameId === game)
              .map((env) => (
                <option key={env.id} value={env.id}>
                  {env.name}
                </option>
              ))}
          </select>
        </label>
        <button className="outline" onClick={reset}>
          新建服务器
        </button>
        {importEnvironment && (
          <button type="button" className="outline" onClick={() => setShowImport((open) => !open)}>
            批量导入区服
          </button>
        )}
      </div>
      {showImport && importEnvironment && (
        <ServerImportPanel
          key={`${user?.tenantId}:${user?.username}:${importEnvironment.id}`}
          environment={importEnvironment}
          onClose={() => setShowImport(false)}
          onComplete={load}
        />
      )}
      {maintenance && canWriteConfig && (
        <ServerMaintenancePanel
          key={maintenance.id}
          server={maintenance}
          stale={!servers.some(({ id, version }) => id === maintenance.id && version === maintenance.version)}
          onClose={() => setMaintenance(undefined)}
          onComplete={load}
        />
      )}
      <div className="grid two">
        {rebind && (
          <ServerBindingPreview
            serverId={rebind.id}
            plan={rebind.plan}
            canCheck={canCheckBindings}
            busy={busy}
            name={bindingName}
            onApply={() => void applyBinding()}
            onClose={() => setRebind(undefined)}
          />
        )}
        <form className="panel config-form" onSubmit={save}>
          <h3>{editing ? '编辑服务器' : '创建服务器'}</h3>
          <div className="inline-fields">
            <label>
              服务器名称
              <input required value={form.name} onChange={(e) => set('name', e.target.value)} placeholder="亚服-01" />
            </label>
            <label>
              节点区域
              <input
                required
                value={form.region}
                onChange={(e) => set('region', e.target.value)}
                placeholder="Asia Pacific"
              />
            </label>
          </div>
          <div className="inline-fields">
            <label>
              游戏
              <select
                value={form.gameId}
                onChange={(e) => {
                  set('gameId', e.target.value);
                  set('environmentId', '');
                }}
              >
                <option value="">请选择</option>
                {games.map((game) => (
                  <option key={game.id} value={game.id}>
                    {game.name}
                  </option>
                ))}
              </select>
            </label>
            <label>
              环境
              <select value={form.environmentId} onChange={(e) => set('environmentId', e.target.value)}>
                <option value="">请选择</option>
                {environments
                  .filter((env) => !form.gameId || env.gameId === Number(form.gameId))
                  .map((env) => (
                    <option key={env.id} value={env.id}>
                      {env.name}
                    </option>
                  ))}
              </select>
            </label>
          </div>
          <label>
            期望状态
            <select
              value={form.status}
              disabled={!!editing?.statusCommandKey}
              onChange={(e) => set('status', e.target.value)}
            >
              {Object.entries(labels).map(([key, label]) => (
                <option key={key} value={key}>
                  {label}
                </option>
              ))}
            </select>
          </label>
          {canReadCommands &&
            commandBindings.map(({ field, kind, label }) => {
              const available = commands.filter(({ executorKind }) => executorKind === kind);
              return (
                <label key={field}>
                  {label}
                  <select
                    aria-label={label}
                    value={form[field] || ''}
                    onChange={(event) => set(field, event.target.value)}
                  >
                    <option value="">未配置</option>
                    {form[field] && !available.some(({ commandKey }) => commandKey === form[field]) && (
                      <option value={form[field]}>{form[field]}（不可用）</option>
                    )}
                    {available.map((command) => (
                      <option key={command.id} value={command.commandKey}>
                        {command.name}
                      </option>
                    ))}
                  </select>
                </label>
              );
            })}
          <label>
            标签（逗号分隔）
            <input value={form.tags} onChange={(e) => set('tags', e.target.value)} placeholder="推荐,新服,活动" />
          </label>
          <div className="inline-fields">
            <label>
              排序
              <input type="number" min="0" value={form.sortOrder} onChange={(e) => set('sortOrder', e.target.value)} />
            </label>
            <label>
              容量
              <input type="number" min="0" value={form.capacity} onChange={(e) => set('capacity', e.target.value)} />
            </label>
            <label>
              在线人数（手工配置）
              <input
                type="number"
                min="0"
                value={form.onlineCount}
                onChange={(e) => set('onlineCount', e.target.value)}
              />
            </label>
          </div>
          <div className="inline-fields">
            <label>
              主数据源
              <select value={form.primaryDataSourceId} onChange={(e) => set('primaryDataSourceId', e.target.value)}>
                <option value="">未绑定</option>
                {sources.map((source) => (
                  <option key={String(source.id)} value={String(source.id)}>
                    {source.name}
                  </option>
                ))}
              </select>
            </label>
            <label>
              备用数据源
              <select value={form.backupDataSourceId} onChange={(e) => set('backupDataSourceId', e.target.value)}>
                <option value="">未绑定</option>
                {sources.map((source) => (
                  <option key={String(source.id)} value={String(source.id)}>
                    {source.name}
                  </option>
                ))}
              </select>
            </label>
          </div>
          <div className="inline-fields">
            <label>
              主 API 绑定
              <select value={form.primaryApiBindingId} onChange={(e) => set('primaryApiBindingId', e.target.value)}>
                <option value="">未绑定</option>
                {bindings.map((binding) => (
                  <option key={String(binding.id)} value={String(binding.id)}>
                    {binding.moduleKey || binding.bindingKey}
                  </option>
                ))}
              </select>
            </label>
            <label>
              备用 API 绑定
              <select value={form.backupApiBindingId} onChange={(e) => set('backupApiBindingId', e.target.value)}>
                <option value="">未绑定</option>
                {bindings.map((binding) => (
                  <option key={String(binding.id)} value={String(binding.id)}>
                    {binding.moduleKey || binding.bindingKey}
                  </option>
                ))}
              </select>
            </label>
          </div>
          <label className="checkbox-label">
            <input
              type="checkbox"
              checked={Boolean(form.recommended)}
              onChange={(e) => set('recommended', e.target.checked)}
            />
            推荐服务器
          </label>
          <label className="checkbox-label">
            <input type="checkbox" checked={Boolean(form.enabled)} onChange={(e) => set('enabled', e.target.checked)} />
            启用服务器
          </label>
          <div className="op-actions">
            <button className="primary" disabled={busy}>
              {editing ? '保存修改' : '创建服务器'}
            </button>
            {editing && (
              <button type="button" className="outline" onClick={reset}>
                取消
              </button>
            )}
          </div>
        </form>
        <div className="panel table-panel">
          <div className="panel-head">
            <div>
              <h3>服务器列表</h3>
              <span>拖拽排序可用上移/下移按钮替代；开服前必须通过绑定健康检查。</span>
            </div>
          </div>
          {!servers.length ? (
            <div className="empty-state">
              <p>暂无服务器</p>
              <span className="muted">创建并绑定第一个游戏服务器。</span>
            </div>
          ) : (
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    <th>服务器</th>
                    <th>作用域</th>
                    <th>期望状态</th>
                    <th>远端状态</th>
                    <th>标签/排序</th>
                    <th>探测与同步</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {servers.map((server, index) => (
                    <tr key={server.id}>
                      <td>
                        <b>
                          {server.recommended ? '★ ' : ''}
                          {server.name}
                        </b>
                        <br />
                        <small>{server.region}</small>
                        {server.maintenanceStartsAt && server.maintenanceEndsAt && server.maintenanceZoneId && (
                          <div className="muted">
                            <small>
                              维护 {serverMaintenanceLabel(server.maintenanceStartsAt, server.maintenanceZoneId)} 至{' '}
                              {serverMaintenanceLabel(server.maintenanceEndsAt, server.maintenanceZoneId)} (
                              {server.maintenanceZoneId})
                            </small>
                          </div>
                        )}
                      </td>
                      <td>
                        游戏 #{server.gameId || '—'}
                        <br />
                        环境 #{server.environmentId || '—'}
                      </td>
                      <td>
                        <span
                          className={
                            'badge ' +
                            (server.status === 'ONLINE'
                              ? 'success'
                              : server.status === 'MAINTENANCE'
                                ? 'warning'
                                : 'neutral')
                          }
                        >
                          {labels[server.status] || server.status}
                        </span>
                      </td>
                      <td>
                        <span>
                          {server.observedAt ? labels[server.observedStatus] || server.observedStatus : '未知'}
                        </span>
                        {server.observedAt && (
                          <>
                            <br />
                            <small>{new Date(server.observedAt).toLocaleString()}</small>
                          </>
                        )}
                      </td>
                      <td>
                        <span>{Array.isArray(server.tags) ? server.tags.join(' · ') : server.tags || '—'}</span>
                        <br />
                        <small>顺序 {server.sortOrder}</small>
                      </td>
                      <td>
                        <span
                          className={
                            'badge ' +
                            (server.lastSyncAt && server.healthStatus === 'HEALTHY'
                              ? 'success'
                              : server.lastSyncAt && server.healthStatus === 'UNHEALTHY'
                                ? 'danger'
                                : 'neutral')
                          }
                        >
                          {server.lastSyncAt ? healthLabels[server.healthStatus] || '未知' : '未知'}
                        </span>
                        <br />
                        <small>
                          {syncLabels[server.syncStatus] ||
                            (server.primaryApiBindingId || server.backupApiBindingId ? '待探测' : '未配置探测')}
                        </small>
                        <br />
                        <small>
                          在线 {server.observedOnlineCount ?? '—'} / {server.capacity || '∞'}
                        </small>
                        {(server.primaryApiBindingId || server.backupApiBindingId) && (
                          <>
                            <br />
                            <small>登录观测 {loginLabel(server.observedLoginOpen)}</small>
                            {server.desiredLoginOpen != null && (
                              <>
                                <br />
                                <small>登录目标 {loginLabel(server.desiredLoginOpen)}</small>
                              </>
                            )}
                            {loginSyncLabels[server.loginSyncStatus] && (
                              <>
                                <br />
                                <small>登录同步 {loginSyncLabels[server.loginSyncStatus]}</small>
                              </>
                            )}
                          </>
                        )}
                      </td>
                      <td>
                        <button className="outline" onClick={() => edit(server)}>
                          编辑
                        </button>
                        {canWriteConfig && (
                          <button
                            type="button"
                            className="outline"
                            onClick={() =>
                              setMaintenance({
                                id: server.id,
                                name: server.name,
                                version: server.version,
                                maintenanceStartsAt: server.maintenanceStartsAt,
                                maintenanceEndsAt: server.maintenanceEndsAt,
                                maintenanceZoneId: server.maintenanceZoneId,
                              })
                            }
                          >
                            维护窗口
                          </button>
                        )}
                        <button className="outline" onClick={() => health(server.id)}>
                          探测远端
                        </button>
                        {canReadCommands && canSubmitLogin && server.loginCommandKey && (
                          <button
                            className="outline"
                            disabled={
                              !server.enabled ||
                              !!server.loginCommandTaskId ||
                              !!server.statusCommandTaskId ||
                              server.healthStatus !== 'HEALTHY' ||
                              typeof server.observedLoginOpen !== 'boolean' ||
                              !commands.some(({ commandKey }) => commandKey === server.loginCommandKey)
                            }
                            onClick={() => {
                              setChange({ kind: 'login', server, next: !server.observedLoginOpen, reason: '' });
                              setRequest(undefined);
                            }}
                          >
                            {server.observedLoginOpen == null
                              ? '变更登录状态'
                              : `申请${loginLabel(!server.observedLoginOpen)}登录`}
                          </button>
                        )}
                        {server.status === 'MAINTENANCE' && (
                          <button
                            className="outline"
                            disabled={
                              !!server.statusCommandTaskId ||
                              !!server.loginCommandTaskId ||
                              (!!server.statusCommandKey && (!canReadCommands || !canSubmit))
                            }
                            onClick={() => status(server, 'ONLINE')}
                          >
                            设为开服
                          </button>
                        )}
                        {server.status !== 'MAINTENANCE' && (
                          <button
                            className="outline"
                            disabled={
                              !!server.statusCommandTaskId ||
                              !!server.loginCommandTaskId ||
                              (!!server.statusCommandKey && (!canReadCommands || !canSubmit))
                            }
                            onClick={() => status(server, 'MAINTENANCE')}
                          >
                            设为维护
                          </button>
                        )}
                        {server.status === 'MAINTENANCE' && (
                          <button
                            className="outline"
                            disabled={
                              !!server.statusCommandTaskId ||
                              !!server.loginCommandTaskId ||
                              (!!server.statusCommandKey && (!canReadCommands || !canSubmit))
                            }
                            onClick={() => status(server, 'OFFLINE')}
                          >
                            设为关服
                          </button>
                        )}
                        <button
                          className="outline"
                          onClick={async () => {
                            try {
                              await setServerRecommended(server.id, !server.recommended);
                              await load();
                            } catch (e) {
                              notice.error(e, '推荐状态更新失败');
                            }
                          }}
                        >
                          {server.recommended ? '取消推荐' : '推荐'}
                        </button>
                        {index > 0 && (
                          <button
                            className="icon-btn"
                            onClick={async () => {
                              await setServerOrder(server.id, index - 1);
                              await load();
                            }}
                          >
                            ↑
                          </button>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      </div>
    </>
  );
}
