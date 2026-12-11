import { useEffect, useMemo, useState } from 'react';
import { Database, Plug, Power, RefreshCw, Save, Trash2 } from 'lucide-react';
import {
  deleteDataSourceRoute,
  getDataSourceConnectors,
  listAdmin,
  listDataSourceRoutes,
  saveDataSourceRoute,
  testDataSourceRoute,
  toggleDataSourceRoute,
  type AdminRecord,
} from '../adminApi';
import { listEnvironments, listGames, type PlatformEnvironment, type PlatformGame } from '../platformApi';
import { useNotice } from '../notifications';
import { useScope } from '../scope';

const text = (value: unknown) => (value == null || value === '' ? '—' : String(value));
const connectorBadge = (item: any) =>
  item.availability === 'UNAVAILABLE' ? 'danger' : item.status === 'COMPATIBLE' ? 'warning' : 'success';

export function DataSourceEnterprisePanel() {
  const { gameId: currentGameId, environmentId: currentEnvironmentId } = useScope();
  void currentGameId;
  void currentEnvironmentId;
  const notice = useNotice();
  const [sources, setSources] = useState<AdminRecord[]>([]);
  const [connectors, setConnectors] = useState<Record<string, unknown>[]>([]);
  const [routes, setRoutes] = useState<Record<string, unknown>[]>([]);
  const [games, setGames] = useState<PlatformGame[]>([]);
  const [environments, setEnvironments] = useState<PlatformEnvironment[]>([]);
  const [zones, setZones] = useState<Record<string, unknown>[]>([]);
  const [form, setForm] = useState<Record<string, unknown>>({
    routeKey: '',
    purpose: 'DEFAULT',
    role: 'PRIMARY',
    dataSourceId: '',
    gameId: '',
    environmentId: '',
    zoneId: '',
    priority: 0,
    weight: 100,
    enabled: true,
  });
  const [editing, setEditing] = useState<Record<string, unknown> | null>(null);
  const [busy, setBusy] = useState(false);

  const load = async () => {
    setBusy(true);
    try {
      const [sourceRows, connectorRows, routeRows, gameRows, environmentRows] = await Promise.all([
        listAdmin('data-sources'),
        getDataSourceConnectors(),
        listDataSourceRoutes(),
        listGames(),
        listEnvironments(),
      ]);
      setSources(sourceRows);
      setConnectors(connectorRows as Record<string, unknown>[]);
      setRoutes(routeRows as Record<string, unknown>[]);
      setGames(gameRows);
      setEnvironments(environmentRows);
      try {
        const zoneResponse = await fetch('/api/operations/regions');
        const zonePayload = await zoneResponse.json();
        setZones(Array.isArray(zonePayload?.data) ? zonePayload.data : Array.isArray(zonePayload) ? zonePayload : []);
      } catch {
        setZones([]);
      }
    } catch (error) {
      notice.error(error, '数据源工作台加载失败');
    } finally {
      setBusy(false);
    }
  };
  useEffect(() => {
    load();
  }, []);

  const reset = () => {
    setEditing(null);
    setForm({
      routeKey: '',
      purpose: 'DEFAULT',
      role: 'PRIMARY',
      dataSourceId: '',
      gameId: '',
      environmentId: '',
      zoneId: '',
      priority: 0,
      weight: 100,
      enabled: true,
    });
  };
  const set = (key: string, value: unknown) => setForm((current) => ({ ...current, [key]: value }));
  const edit = (row: Record<string, unknown>) => {
    setEditing(row);
    setForm({ ...form, ...row });
  };
  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    try {
      await saveDataSourceRoute(
        {
          ...form,
          dataSourceId: Number(form.dataSourceId),
          gameId: form.gameId || null,
          environmentId: form.environmentId || null,
          zoneId: form.zoneId || null,
          priority: Number(form.priority),
          weight: Number(form.weight),
        },
        editing?.id as string | number | undefined,
      );
      notice.success(editing ? '路由已更新' : '路由已创建');
      reset();
      await load();
    } catch (error) {
      notice.error(error, '路由保存失败');
    }
  };
  const compatibleSources = useMemo(() => sources.filter((source) => source.enabled !== false), [sources]);
  const sourceCapability = (id: unknown) => {
    const source = sources.find((item) => String(item.id) === String(id));
    const type =
      String(source?.sourceType || 'HTTP_JSON').toUpperCase() === 'SQL_READONLY'
        ? String(source?.databaseType || 'MYSQL')
        : 'HTTP_JSON';
    return connectors.find((item: any) => item.databaseType === type);
  };
  const statusLabel = (status: unknown) =>
    (({ HEALTHY: '健康', UNKNOWN: '未测试', DEGRADED: '降级', UNHEALTHY: '不可用', UNAVAILABLE: '未安装' }) as any)[
      String(status)
    ] || text(status);

  return (
    <>
      <div className="page-title">
        <div>
          <h1>数据源企业接入</h1>
          <p>统一管理 API、数据库连接器与游戏/环境/分区路由；不可用连接器不会假装可执行。</p>
        </div>
        <button className="outline" onClick={load} disabled={busy}>
          <RefreshCw size={15} />
          刷新
        </button>
      </div>
      <div className="connector-grid">
        {connectors.map((connector: any) => (
          <div className="connector-card panel" key={String(connector.databaseType)}>
            <div className="connector-card-title">
              <Database size={17} />
              <b>{connector.displayName}</b>
              <span className={'badge ' + connectorBadge(connector)}>
                {connector.availability === 'UNAVAILABLE'
                  ? '未安装'
                  : connector.status === 'COMPATIBLE'
                    ? '兼容模式'
                    : '可用'}
              </span>
            </div>
            <small>
              {connector.protocol} · {connector.readOnly ? '只读' : '读写'} · 健康检查
              {connector.healthCheck ? '支持' : '不可用'}
            </small>
            <p className="muted">{connector.reason || '受控连接器已就绪'}</p>
          </div>
        ))}
      </div>
      <div className="grid two">
        <form className="panel config-form" onSubmit={submit}>
          <h3>{editing ? '编辑作用域路由' : '创建作用域路由'}</h3>
          <label>
            路由名称
            <input
              required
              value={String(form.routeKey || '')}
              onChange={(e) => set('routeKey', e.target.value)}
              placeholder="player-read-prod"
            />
          </label>
          <label>
            数据源
            <select
              required
              value={String(form.dataSourceId || '')}
              onChange={(e) => set('dataSourceId', e.target.value)}
            >
              <option value="">请选择已启用数据源</option>
              {compatibleSources.map((source) => (
                <option key={String(source.id)} value={String(source.id)}>
                  {text(source.name)} · {text(source.databaseType || source.sourceType)}
                </option>
              ))}
            </select>
          </label>
          {Boolean(form.dataSourceId && sourceCapability(form.dataSourceId)?.availability === 'UNAVAILABLE') && (
            <div className="connector-notice warning">
              {String(sourceCapability(form.dataSourceId)?.reason || '该连接器不可用')}，不能启用执行路由。
            </div>
          )}
          <div className="inline-fields">
            <label>
              用途
              <select value={String(form.purpose)} onChange={(e) => set('purpose', e.target.value)}>
                <option>DEFAULT</option>
                <option>PLAYER_READ</option>
                <option>LOG_READ</option>
                <option>PAYMENT_READ</option>
                <option>API</option>
              </select>
            </label>
            <label>
              角色
              <select value={String(form.role)} onChange={(e) => set('role', e.target.value)}>
                <option>PRIMARY</option>
                <option>BACKUP</option>
              </select>
            </label>
          </div>
          <div className="inline-fields">
            <label>
              游戏（可选）
              <select
                value={String(form.gameId || '')}
                onChange={(e) => {
                  set('gameId', e.target.value);
                  set('environmentId', '');
                }}
              >
                <option value="">租户默认</option>
                {games.map((game) => (
                  <option key={game.id} value={game.id}>
                    {game.name}
                  </option>
                ))}
              </select>
            </label>
            <label>
              环境（可选）
              <select value={String(form.environmentId || '')} onChange={(e) => set('environmentId', e.target.value)}>
                <option value="">游戏默认</option>
                {environments
                  .filter((item) => !form.gameId || item.gameId === Number(form.gameId))
                  .map((environment) => (
                    <option key={environment.id} value={environment.id}>
                      {environment.name}
                    </option>
                  ))}
              </select>
            </label>
          </div>
          <label>
            分区（可选）
            <select value={String(form.zoneId || '')} onChange={(e) => set('zoneId', e.target.value)}>
              <option value="">环境默认</option>
              {zones.map((zone: any) => (
                <option key={String(zone.id)} value={String(zone.id)}>
                  {zone.name}
                </option>
              ))}
            </select>
          </label>
          <div className="inline-fields">
            <label>
              优先级
              <input
                type="number"
                min="0"
                max="100000"
                value={String(form.priority)}
                onChange={(e) => set('priority', e.target.value)}
              />
            </label>
            <label>
              权重
              <input
                type="number"
                min="1"
                max="100"
                value={String(form.weight)}
                onChange={(e) => set('weight', e.target.value)}
              />
            </label>
          </div>
          <label className="checkbox-label">
            <input type="checkbox" checked={Boolean(form.enabled)} onChange={(e) => set('enabled', e.target.checked)} />
            启用路由
          </label>
          <div className="op-actions">
            <button className="primary" disabled={busy || !form.dataSourceId}>
              <Save size={15} />
              {editing ? '保存修改' : '创建路由'}
            </button>
            {editing && (
              <button type="button" className="outline" onClick={reset}>
                取消编辑
              </button>
            )}
          </div>
        </form>
        <div className="panel table-panel">
          <div className="panel-head">
            <div>
              <h3>作用域路由</h3>
              <span>精确度：分区 → 环境 → 游戏 → 租户默认；同层按优先级和主备选择</span>
            </div>
          </div>
          {!routes.length ? (
            <div className="empty-state">
              <p>还没有数据源路由</p>
              <span className="muted">创建路由后，页面和查询可以按当前作用域解析数据源。</span>
            </div>
          ) : (
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    <th>路由</th>
                    <th>用途/角色</th>
                    <th>作用域</th>
                    <th>状态</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {routes.map((route: any) => (
                    <tr key={String(route.id)}>
                      <td>
                        <b>{route.routeKey}</b>
                        <br />
                        <small>
                          {String(sourceCapability(route.dataSourceId)?.displayName || `数据源 #${route.dataSourceId}`)}
                        </small>
                      </td>
                      <td>
                        {route.purpose}
                        <br />
                        <span className="badge neutral">
                          {route.role} · P{route.priority}
                        </span>
                      </td>
                      <td>
                        {route.zoneId
                          ? `分区 #${route.zoneId}`
                          : route.environmentId
                            ? `环境 #${route.environmentId}`
                            : route.gameId
                              ? `游戏 #${route.gameId}`
                              : '租户默认'}
                      </td>
                      <td>
                        <span
                          className={
                            'badge ' +
                            (route.healthStatus === 'HEALTHY'
                              ? 'success'
                              : route.healthStatus === 'UNAVAILABLE'
                                ? 'danger'
                                : 'neutral')
                          }
                        >
                          {statusLabel(route.healthStatus)}
                        </span>
                        <br />
                        <small>{route.lastError || '—'}</small>
                      </td>
                      <td>
                        <button className="outline" onClick={() => edit(route)}>
                          编辑
                        </button>{' '}
                        <button
                          className="outline"
                          onClick={async () => {
                            try {
                              await testDataSourceRoute(route.id);
                              notice.success('路由健康检查已执行');
                              await load();
                            } catch (error) {
                              notice.error(error, '健康检查失败');
                            }
                          }}
                        >
                          <Plug size={14} />
                          测试
                        </button>{' '}
                        <button
                          className="outline"
                          onClick={async () => {
                            try {
                              await toggleDataSourceRoute(route.id, !route.enabled);
                              await load();
                            } catch (error) {
                              notice.error(error, '状态更新失败');
                            }
                          }}
                        >
                          <Power size={14} />
                          {route.enabled ? '停用' : '启用'}
                        </button>{' '}
                        <button
                          className="icon-btn danger-text"
                          onClick={async () => {
                            if (window.confirm('确定删除此路由吗？')) {
                              await deleteDataSourceRoute(route.id);
                              await load();
                            }
                          }}
                        >
                          <Trash2 size={14} />
                        </button>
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
