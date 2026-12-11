import { lazy, Suspense, useEffect, useRef, useState } from 'react';
import { BrowserRouter, Routes, Route, NavLink, useNavigate, useLocation } from 'react-router-dom';
import {
  LayoutDashboard,
  Users,
  Mail,
  Megaphone,
  Ticket,
  Layers,
  ClipboardList,
  Search,
  Bell,
  ChevronRight,
  Eye,
  Edit3,
  Download,
  LogOut,
  Menu,
  X,
  ShieldCheck,
  Activity,
  Send,
  Settings2,
  Link2,
  Gamepad2,
  ServerCog,
  Workflow,
  DatabaseZap,
  Command,
  FileSearch,
  ShieldAlert,
} from 'lucide-react';
import './styles.css';
import './styles.lowcode.css';
import './styles.datasource.css';
import './styles.query.css';
import './styles.scheduler.css';
import './styles.server.css';
import './styles.redeem.css';
import './styles.federation.css';
import { apiClient, apiUrl } from './apiClient';
import { announcementRequest, mailRequest, operationDefinitions } from './operations/operationDefinitions';
import {
  createIdempotencyKey,
  previewOperation,
  submitOperation,
  saveMailDraft,
  updateAnnouncementStatus,
  getRedeemCodeStats,
  exportRedeemCodes,
} from './operations/operationsApi';
import {
  getAnalytics,
  getDashboardSummary,
  listOperations,
  getAuditLogs,
  getPublishedPage,
  type PublishedPage,
} from './adminApi';
import { listAdmin } from './adminApi';
import { DynamicPageRenderer } from './components/DynamicPageRenderer';
import { PageAdmin } from './components/PageAdmin';
import { ServerManagementPage } from './components/ServerManagementPage';
import { PlayerDirectoryPage, PlayerProfilePage } from './components/PlayerDirectoryPage';
import { SupportTicketsPage, SupportTicketCreatePage } from './support/SupportTicketsPage';
import { SupportTicketDetailPage } from './support/SupportTicketDetailPage';
import { ScopedRedeemCodeManagementPage } from './components/RedeemCodeManagementPage';
import { AnalyticsDashboard } from './components/AnalyticsDashboard';
import { ResourceAdmin } from './components/ResourceAdmin';
import { TasksPage } from './components/TasksPage';
import { UsersPage } from './components/UsersPage';
import { ApprovalsPage } from './components/ApprovalsPage';
import { ExportApprovalsPage } from './operations/ExportApprovalsPage';
import { MailSchedulePanel } from './operations/MailSchedulePanel';
import { OperationContentEditor, type MessageBlock } from './operations/OperationContentEditor';
import { MailRewardEditor, type MailRewardAttachment } from './operations/MailRewardEditor';
import { AnnouncementSchedulePanel } from './operations/AnnouncementSchedulePanel';
import {
  EnterpriseGamesPage,
  ResourceRegistryPage,
  CommandCenterPage,
  WorkflowStudioPage,
  ConnectorsPage,
  TenantSettingsPage,
  SecurityGovernancePage,
} from './components/enterprise/EnterprisePages';
import type { OperationKind } from './types/operations';
import { AuthProvider, canAccess, hasAllowedRole, ProtectedRoute, useAuth } from './auth';
import { ThemeProvider, useTheme } from './theme';
import { ScopeProvider, useScope } from './scope';
import { NoticeProvider, useNotice } from './notifications';
import { navigationKey, navigationGroup, NAVIGATION_GROUPS, routeAccess } from './navigation';
const DataPlatformPage = lazy(() =>
  import('./dataPlatform/DataPlatformPage').then((module) => ({ default: module.DataPlatformPage })),
);
const QueryWorkspacePage = lazy(() =>
  import('./dataPlatform/QueryWorkspacePage').then((module) => ({ default: module.QueryWorkspacePage })),
);
const ExecutionHubPage = lazy(() =>
  import('./dataPlatform/execution/ExecutionHubPage').then((module) => ({ default: module.ExecutionHubPage })),
);
export type Permission = 'admin' | 'operator' | 'viewer';
const nav = [
  ['/dashboard', '仪表盘', LayoutDashboard],
  ['/players', '玩家查询', Users],
  ['/support-tickets', '客服工单', Ticket],
  ['/users', '用户管理', Users],
  ['/tasks', '任务中心', ClipboardList],
  ['/scheduled-jobs', '定时任务', ClipboardList],
  ['/approvals', '审批中心', ClipboardList],
  ['/export-approvals', '导出审批', ClipboardList],
  ['/mail', '邮件管理', Mail],
  ['/notices', '公告管理', Megaphone],
  ['/codes', '兑换码', Ticket],
  ['/servers', '分区管理', Layers],
  ['/mutations', '数据修改', Edit3],
  ['/audit', '审计日志', ClipboardList],
  ['/integrations', '接入管理', Layers],
  ['/secrets', '密钥管理', ShieldCheck],
  ['/data-sources', '数据源', Layers],
  ['/sdk-integrations', 'SDK 集成', Activity],
  ['/api-definitions', '接口配置', Activity],
  ['/api-parameters', '接口参数', Settings2],
  ['/module-bindings', '模块绑定', Link2],
  ['/pages', '页面配置', Edit3],
  ['/analytics', '数据分析', Activity],
  ['/games', '游戏与环境', Gamepad2],
  ['/resources', '资源注册表', DatabaseZap],
  ['/queries', '通用查询', FileSearch],
  ['/commands', '命令中心', Command],
  ['/exports', '导出中心', Download],
  ['/workflows', '工作流管理', Workflow],
  ['/connectors', '连接器', ServerCog],
  ['/tenant-settings', '租户设置', Settings2],
  ['/security-governance', '安全治理', ShieldAlert],
] as const;
function RoutedPage({ path, children }: { path: string; children: React.ReactNode }) {
  const access = routeAccess(path);
  return (
    <ProtectedRoute roles={access?.roles as any} permissions={access?.permissions}>
      {children}
    </ProtectedRoute>
  );
}

function Shell({ children }: { children: React.ReactNode }) {
  const [open, setOpen] = useState(false);
  const navg = useNavigate();
  const location = useLocation();
  const { user, logout } = useAuth();
  const { games, environments, gameId, environmentId, setGameId, setEnvironmentId } = useScope();
  const theme = useTheme();
  const role = String(user?.role || '').toUpperCase();
  const visibleNav = nav
    .filter(([to]) => theme.navigation.includes(navigationKey(to)))
    .filter(([to]) => {
      const access = routeAccess(to);
      return Boolean(user && canAccess(user, access?.roles, access?.permissions));
    });
  return (
    <div className="app">
      <aside className={open ? 'sidebar open' : 'sidebar'}>
        <div className="brand">
          {theme.logoUrl ? (
            <img className="brand-logo" src={theme.logoUrl} alt="" />
          ) : (
            <div className="brandmark">GM</div>
          )}
          <div>
            <b>{theme.displayName}</b>
            <span>{theme.loginSubtitle}</span>
          </div>
          <button className="mobile-close" onClick={() => setOpen(false)}>
            <X size={18} />
          </button>
        </div>
        <div className="workspace" title="请求会按当前作用域隔离">
          <span
            className={
              environments.find((item) => item.id === environmentId)?.stage === 'PROD' ? 'dot production' : 'dot'
            }
          />
          <select
            aria-label="选择游戏"
            value={gameId ?? ''}
            onChange={(e) => setGameId(e.target.value ? Number(e.target.value) : undefined)}
          >
            <option value="">选择游戏</option>
            {games.map((game) => (
              <option key={game.id} value={game.id}>
                {game.name}
              </option>
            ))}
          </select>
          <select
            aria-label="选择环境"
            value={environmentId ?? ''}
            onChange={(e) => setEnvironmentId(e.target.value ? Number(e.target.value) : undefined)}
            disabled={!gameId}
          >
            <option value="">选择环境</option>
            {environments
              .filter((item) => item.gameId === gameId)
              .map((environment) => (
                <option key={environment.id} value={environment.id}>
                  {environment.name || environment.environmentKey}
                </option>
              ))}
          </select>
        </div>
        <nav>
          {NAVIGATION_GROUPS.map((group) => {
            const items = visibleNav.filter(([to]) => group.items.includes(navigationKey(to)));
            if (!items.length) return null;
            return (
              <div className="nav-group" key={group.label}>
                <span className="nav-group-title">{group.label}</span>
                {items.map(([to, label, Icon]) => (
                  <NavLink
                    onClick={() => setOpen(false)}
                    className={({ isActive }) => (isActive ? 'active' : '')}
                    to={to}
                    key={to}
                  >
                    <Icon size={18} />
                    <span>{label}</span>
                  </NavLink>
                ))}
              </div>
            );
          })}
        </nav>
        <div className="sidebar-foot">
          <div className="avatar">{(user?.username || '?').slice(0, 2).toUpperCase()}</div>
          <div>
            <b>{user?.username || '用户'}</b>
            <span>{role || '用户'}</span>
          </div>
          <LogOut
            onClick={async () => {
              try {
                await logout();
              } catch {
                /* Local session is cleared even if the server is unreachable. */
              }
              navg('/login');
            }}
            className="logout"
            size={17}
          />
        </div>
      </aside>
      <main className="main">
        <header>
          <button className="menu" onClick={() => setOpen(true)}>
            <Menu />
          </button>
          <div className="crumb">
            控制台 <ChevronRight size={14} />
            <strong>{nav.find((n) => location.pathname.startsWith(n[0]))?.[1] || '工作区'}</strong>
          </div>
          <div className="header-actions">
            <span className="status">
              <Activity size={15} /> 已登录工作区
            </span>
            <Bell size={19} />
            <div className="top-avatar">{(user?.username || '?').slice(0, 2).toUpperCase()}</div>
          </div>
        </header>
        <section className="content" key={`${gameId ?? 'all'}:${environmentId ?? 'all'}`}>
          {children}
        </section>
      </main>
    </div>
  );
}
function Login() {
  const theme = useTheme();
  const nav = useNavigate();
  const { search } = useLocation();
  const { login, loading, user } = useAuth();
  const notice = useNotice();
  const [busy, setBusy] = useState(false);
  const [needsMfa, setNeedsMfa] = useState(false);
  const [provider, setProvider] = useState<string>();
  const [challenge, setChallenge] = useState<{ token: string; header: string }>();
  const [challengeFailed, setChallengeFailed] = useState(false);
  const oidc = new URLSearchParams(search).get('oidc');
  const oidcMfa = oidc === 'mfa' && !challengeFailed;
  useEffect(() => {
    let active = true;
    apiClient<{ data: { enabled: boolean; providerName?: string } }>('/api/auth/oidc/status')
      .then(({ data }) => {
        if (active && data.enabled) setProvider(data.providerName ?? '企业单点登录');
      })
      .catch(() => undefined);
    return () => {
      active = false;
    };
  }, []);
  useEffect(() => {
    if (oidc === 'complete' && user && !loading) nav('/dashboard', { replace: true });
  }, [oidc, user, loading, nav]);
  useEffect(() => {
    if (oidc !== 'mfa') return;
    let active = true;
    apiClient<{ data: { token: string; header: string } }>('/api/auth/oidc/challenge')
      .then(({ data }) => {
        if (active) setChallenge(data);
      })
      .catch(() => {
        if (active) setChallengeFailed(true);
      });
    return () => {
      active = false;
    };
  }, [oidc]);
  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (oidcMfa && !challenge) return;
    setBusy(true);
    const form = e.currentTarget as HTMLFormElement;
    const data = new FormData(form);
    try {
      const result: any =
        oidcMfa && challenge
          ? await apiClient('/api/auth/oidc/finish', {
              method: 'POST',
              headers: { [challenge.header]: challenge.token },
              body: JSON.stringify({ code: data.get('mfaCode') }),
            })
          : await apiClient('/api/auth/login', {
              method: 'POST',
              body: JSON.stringify({
                username: data.get('username'),
                password: data.get('password'),
                ...(needsMfa ? { mfaCode: data.get('mfaCode') } : {}),
              }),
            });
      await login(result.data?.token || result.data?.accessToken || result.token || result.accessToken, {
        username: result.data?.username,
        role: result.data?.role,
      });
      nav('/dashboard');
    } catch (err: any) {
      if (err?.code === 'MFA_REQUIRED' || err?.code === 'MFA_INVALID') setNeedsMfa(true);
      notice.error(err, '登录失败');
    } finally {
      setBusy(false);
    }
  };
  return (
    <div className="login">
      <div className="login-art">
        {theme.logoUrl ? (
          <img className="brand-logo" src={theme.logoUrl} alt="" />
        ) : (
          <div className="brandmark big">GM</div>
        )}
        <h1>{theme.displayName}</h1>
        <p>{theme.loginSubtitle}</p>
        <div className="art-stats">
          <span>
            <b>统一入口</b> 运营与数据管理
          </span>
          <span>
            <b>私有部署</b> 企业自主管理
          </span>
        </div>
      </div>
      <form className="login-card" onSubmit={submit}>
        {theme.logoUrl ? (
          <img className="brand-logo" src={theme.logoUrl} alt="" />
        ) : (
          <div className="brandmark">GM</div>
        )}
        <h2>{theme.loginTitle}</h2>
        <p className="muted">登录您的运营工作台</p>
        {(oidc === 'failed' || challengeFailed || (oidc === 'complete' && !loading && !user)) && (
          <p role="alert">单点登录未完成，请确认账号绑定后重试。</p>
        )}
        {!oidcMfa && (
          <>
            <label>
              账号
              <input name="username" required placeholder="请输入账号" />
            </label>
            <label>
              密码
              <input name="password" required type="password" placeholder="请输入密码" />
            </label>
          </>
        )}
        {(needsMfa || oidcMfa) && (
          <label>
            动态验证码或恢复码
            <input name="mfaCode" autoComplete="one-time-code" required maxLength={24} />
          </label>
        )}
        <p className="login-session-note">登录状态由安全会话管理，如需重置密码请联系管理员。</p>
        <button className="primary full" disabled={busy || (oidcMfa && !challenge)}>
          {busy ? '登录中…' : oidcMfa ? '完成单点登录' : '登录工作台'} <ChevronRight size={17} />
        </button>
        {oidcMfa ? (
          <NavLink to="/login">返回账号登录</NavLink>
        ) : (
          provider && (
            <a className="outline full" href={apiUrl('/api/auth/oidc/authorize/gmweb')}>
              {provider}
            </a>
          )
        )}
        <p className="login-hint">
          <ShieldCheck size={14} /> 账号登录已启用安全审计
        </p>
      </form>
    </div>
  );
}
type ListKind = 'mail' | 'notices' | 'codes' | 'servers' | 'audit';
const listConfig: Record<ListKind, { headers: string[]; load: () => Promise<any[][]> }> = {
  mail: {
    headers: ['标题', '目标范围', '状态'],
    load: async () =>
      (await listOperations('mails')).map((x: any) => [x.title || '', x.targetScope || '', x.status || '']),
  },
  notices: {
    headers: ['标题', '发布区域', '状态'],
    load: async () =>
      (await listOperations('announcements')).map((x: any) => [x.title || '', x.region || '', x.status || '']),
  },
  codes: {
    headers: ['兑换码', '批次', '奖励', '状态'],
    load: async () =>
      (await listOperations('redeem-codes')).map((x: any) => [
        x.code || '',
        x.batchName || '',
        x.reward || '',
        x.status || '',
      ]),
  },
  servers: {
    headers: ['分区名称', '节点区域', '状态'],
    load: async () => (await listOperations('regions')).map((x: any) => [x.name || '', x.region || '', x.status || '']),
  },
  audit: {
    headers: ['操作人', '操作', '目标', '时间', '详情'],
    load: async () =>
      (await getAuditLogs()).map((x: any) => [
        x.operator || '',
        x.action || '',
        x.target || '',
        x.createdAt ? String(x.createdAt).replace('T', ' ').slice(0, 19) : '',
        x.detail || '',
      ]),
  },
};
function PageTitle({ title, desc, action }: { title: string; desc: string; action?: React.ReactNode }) {
  return (
    <div className="page-title">
      <div>
        <h1>{title}</h1>
        <p>{desc}</p>
      </div>
      {action}
    </div>
  );
}
function Stat({
  label,
  value,
  change,
  icon: Icon,
  color,
}: {
  label: string;
  value: string;
  change: string;
  icon: any;
  color: string;
}) {
  return (
    <div className="stat">
      <div className={'stat-icon ' + color}>
        <Icon size={20} />
      </div>
      <div>
        <span>{label}</span>
        <b>{value}</b>
        <small className={change.startsWith('+') ? 'up' : ''}>{change}</small>
      </div>
    </div>
  );
}
function Dashboard() {
  const [summary, setSummary] = useState<Record<string, unknown> | null>(null);
  const [trend, setTrend] = useState<Record<string, number>>({});
  const [recent, setRecent] = useState<any[]>([]);
  const { games, environments } = useScope();
  useEffect(() => {
    getDashboardSummary()
      .then((r: any) => setSummary(r.data ?? r))
      .catch(() => setSummary(null));
    getAnalytics('overview', {
      from: new Date(Date.now() - 6 * 86400000).toISOString().slice(0, 10),
      to: new Date().toISOString().slice(0, 10),
    })
      .then((r: any) => setTrend((r.data ?? r).dau || {}))
      .catch(() => setTrend({}));
    getAuditLogs()
      .then((rows) => setRecent(rows.slice(0, 4)))
      .catch(() => setRecent([]));
  }, []);
  const metric = (key: string) => (summary?.[key] == null ? '—' : String(summary[key]));
  const [setupResources, setSetupResources] = useState<Record<string, any[]>>({});
  useEffect(() => {
    Promise.all(
      ['integrations', 'pages', 'api-definitions'].map(
        async (resource) => [resource, await listAdmin(resource as any)] as const,
      ),
    )
      .then((items) => setSetupResources(Object.fromEntries(items)))
      .catch(() => setSetupResources({}));
  }, []);
  const setupSteps = [
    { label: '创建游戏', done: games.length > 0, path: '/games' },
    { label: '配置开发环境', done: environments.some((item) => item.stage === 'DEV'), path: '/games' },
    {
      label: '配置远程连接',
      done: (setupResources.integrations || []).some((item) => item.enabled !== false),
      path: '/integrations',
    },
    {
      label: '发布第一个页面',
      done: (setupResources.pages || []).some((item) => item.published && item.enabled !== false),
      path: '/pages',
    },
  ];
  return (
    <>
      <PageTitle
        title="仪表盘"
        desc="实时掌握游戏运营核心指标"
        action={
          <button
            className="outline"
            onClick={() => {
              const rows = [
                ['指标', '数值'],
                ['邮件总数', metric('mails')],
                ['公告总数', metric('announcements')],
                ['兑换码批次', metric('redeemCodes')],
                ['分区数量', metric('regions')],
                ['审计记录', metric('auditLogs')],
              ];
              const csv = rows.map((r) => r.join(',')).join('\n');
              const url = URL.createObjectURL(new Blob([csv], { type: 'text/csv' }));
              const a = document.createElement('a');
              a.href = url;
              a.download = 'dashboard-summary.csv';
              a.click();
              URL.revokeObjectURL(a.href);
              URL.revokeObjectURL(url);
            }}
          >
            <Download size={16} /> 导出报表
          </button>
        }
      />
      <div className="setup-card panel">
        <div className="panel-head">
          <div>
            <h3>快速完成初始化</h3>
            <span>按顺序完成配置，即可开始运营</span>
          </div>
          <b>{Math.round((setupSteps.filter((step) => step.done).length / setupSteps.length) * 100)}%</b>
        </div>
        <div className="setup-steps">
          {setupSteps.map((step) => (
            <button
              className={step.done ? 'setup-step done' : 'setup-step'}
              key={step.label}
              onClick={() => {
                location.href = step.path;
              }}
            >
              <span>{step.done ? '✓' : '○'}</span>
              <span>{step.label}</span>
              <ChevronRight size={15} />
            </button>
          ))}
        </div>
      </div>
      <div className="stats">
        <Stat label="邮件总数" value={metric('mails')} change="运营邮件记录" icon={Mail} color="blue" />
        <Stat label="公告总数" value={metric('announcements')} change="游戏公告记录" icon={Megaphone} color="green" />
        <Stat label="兑换码批次" value={metric('redeemCodes')} change="活动兑换码记录" icon={Ticket} color="orange" />
        <Stat label="审计记录" value={metric('auditLogs')} change="全部操作审计" icon={ClipboardList} color="purple" />
      </div>
      <div className="grid two">
        <div className="panel chart">
          <div className="panel-head">
            <div>
              <h3>玩家活跃趋势</h3>
              <span>近 7 天 DAU</span>
            </div>
          </div>
          <div className="bars">
            {Object.keys(trend).length ? (
              Object.entries(trend).map(([day, value]) => (
                <div className="bar-wrap" key={day}>
                  <div
                    className="bar"
                    style={{
                      height: Math.max(4, Math.round((value / Math.max(...Object.values(trend), 1)) * 100)) + '%',
                    }}
                  />
                  <span>{day.slice(5)}</span>
                </div>
              ))
            ) : (
              <p className="muted">暂无活跃数据</p>
            )}
          </div>
        </div>
        <div className="panel">
          <div className="panel-head">
            <h3>快捷操作</h3>
          </div>
          <div className="quick">
            {[
              [Mail, '发送邮件', '向玩家发送运营邮件'],
              [Megaphone, '发布公告', '创建新的游戏公告'],
              [Ticket, '生成兑换码', '批量生成活动兑换码'],
              [Users, '查询玩家', '查看玩家详细信息'],
            ].map(([I, t, d]: any) => (
              <button
                key={t}
                onClick={() =>
                  (location.href = ['/mail', '/notices', '/codes', '/players'][
                    ['发送邮件', '发布公告', '生成兑换码', '查询玩家'].indexOf(t)
                  ])
                }
              >
                <I size={19} />
                <span>
                  <b>{t}</b>
                  <small>{d}</small>
                </span>
                <ChevronRight size={16} />
              </button>
            ))}
          </div>
        </div>
      </div>
      <div className="panel activity">
        <div className="panel-head">
          <h3>最近动态</h3>
          <a onClick={() => (location.href = '/audit')} style={{ cursor: 'pointer' }}>
            查看全部
          </a>
        </div>
        {recent.length ? (
          recent.map((r: any, i) => (
            <div className="activity-row" key={r.id ?? i}>
              <div className="activity-icon">
                <Edit3 size={15} />
              </div>
              <div>
                <b>{r.action}</b>
                <span>
                  {r.operator} · {r.createdAt ? String(r.createdAt).replace('T', ' ').slice(0, 19) : ''}
                </span>
              </div>
            </div>
          ))
        ) : (
          <p className="muted">暂无审计记录</p>
        )}
      </div>
    </>
  );
}
function DataTable({ kind, title }: { kind: ListKind; title: string }) {
  const config = listConfig[kind];
  const [rows, setRows] = useState<any[][]>([]);
  const [loading, setLoading] = useState(true);
  const [keyword, setKeyword] = useState('');
  const notice = useNotice();
  const load = () => {
    setLoading(true);
    config
      .load()
      .then(setRows)
      .catch((e) => notice.error(e, '数据加载失败'))
      .finally(() => setLoading(false));
  };
  useEffect(load, [kind]);
  const filtered = keyword ? rows.filter((row) => row.some((cell) => String(cell).includes(keyword))) : rows;
  return (
    <div className="panel table-panel">
      <div className="toolbar">
        <div className="search">
          <Search size={16} />
          <input placeholder="搜索关键词..." value={keyword} onChange={(e) => setKeyword(e.target.value)} />
        </div>
        <button className="outline" onClick={load}>
          刷新
        </button>
      </div>
      <div className="table-scroll">
        {loading ? (
          <p className="muted" style={{ padding: 20 }}>
            正在加载{title}数据…
          </p>
        ) : !filtered.length ? (
          <p className="muted" style={{ padding: 20 }}>
            暂无数据
          </p>
        ) : (
          <table>
            <thead>
              <tr>
                {config.headers.map((h) => (
                  <th key={h}>{h}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {filtered.map((row, i) => (
                <tr key={i}>
                  {row.map((v, j) => (
                    <td key={j}>
                      {j === 2 && (kind === 'servers' || kind === 'mail' || kind === 'notices' || kind === 'codes') ? (
                        <span
                          className={
                            'badge ' +
                            (String(v)
                              .toUpperCase()
                              .match(/ACTIVE|ONLINE|ENABLED|SENT|PUBLISHED|SUCCESS/)
                              ? 'success'
                              : String(v)
                                    .toUpperCase()
                                    .match(/BANNED|FAILED|OFFLINE|DISABLED/)
                                ? 'danger'
                                : 'neutral')
                          }
                        >
                          {String(v)}
                        </span>
                      ) : (
                        String(v)
                      )}
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
      <div className="pagination">共 {filtered.length} 条</div>
    </div>
  );
}
function Listing({ kind, title, desc }: { kind: ListKind; title: string; desc: string }) {
  return (
    <>
      <PageTitle title={title} desc={desc} />
      <DataTable kind={kind} title={title} />
    </>
  );
}
export { MailSchedulePanel };

function OperationPage({ kind, title }: { kind: OperationKind; title: string }) {
  const definition = operationDefinitions[kind];
  const { gameId, environmentId } = useScope();
  const [values, setValues] = useState<Record<string, unknown>>(definition.defaults);
  const [preview, setPreview] = useState<any>(null);
  const [result, setResult] = useState<any>(null);
  const notice = useNotice();
  const [busy, setBusy] = useState(false);
  const [confirmed, setConfirmed] = useState(false);
  const [showJson, setShowJson] = useState(false);
  const [stats, setStats] = useState<any>(null);
  const draftRevision = useRef(0);
  const [mailTimezone, setMailTimezone] = useState(() => Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC');
  const [scheduleOffsets, setScheduleOffsets] = useState<string[]>([]);
  const [announcementRefresh, setAnnouncementRefresh] = useState(0);
  const pendingRequestKey = useRef<string | null>(null);
  const mailScope = `${gameId ?? ''}:${environmentId ?? ''}`;
  const priorMailScope = useRef(mailScope);
  useEffect(() => {
    if (priorMailScope.current === mailScope) return;
    priorMailScope.current = mailScope;
    if (kind !== 'mails') return;
    draftRevision.current++;
    pendingRequestKey.current = null;
    setValues((current) =>
      current.rewardAttachment
        ? {
            ...current,
            rewardAttachment: {
              environmentId: environmentId == null ? '' : String(environmentId),
              itemId: '',
              itemRevision: '',
              catalogueStamp: '',
              quantity: 1,
            },
          }
        : current,
    );
    setPreview(null);
    setResult(null);
    setConfirmed(false);
  }, [environmentId, kind, mailScope]);
  const requestValues =
    kind === 'announcements'
      ? announcementRequest(values)
      : kind === 'mails'
        ? mailRequest(values, mailTimezone)
        : values;
  const fields =
    kind === 'mails'
      ? definition.fields.filter(
          (field) =>
            (field.key !== 'region' || values.targetScope === 'REGION') &&
            (field.key !== 'playerIds' || values.targetScope === 'PLAYER'),
        )
      : definition.fields;
  useEffect(() => {
    if (kind === 'redeem-codes')
      getRedeemCodeStats()
        .then((r: any) => setStats(r.data ?? r))
        .catch(() => setStats(null));
  }, [kind]);
  const update = (key: string, value: string) => {
    let next: unknown = value;
    const field = definition.fields.find((x) => x.key === key);
    if (field?.type === 'number') next = value === '' ? '' : Number(value);
    if (field?.type === 'json') {
      try {
        next = value ? JSON.parse(value) : undefined;
      } catch {
        next = value;
      }
    }
    if (key === 'timezone') {
      setMailTimezone(value);
      setScheduleOffsets([]);
      updateValues({ scheduledOffset: undefined });
    } else if (key === 'scheduledLocalAt') {
      setScheduleOffsets([]);
      updateValues({ scheduledLocalAt: value || undefined, scheduledOffset: undefined });
    } else {
      updateValues({ [key]: next });
    }
  };
  const updateValues = (patch: Record<string, unknown>) => {
    draftRevision.current++;
    pendingRequestKey.current = null;
    setValues((current) => ({ ...current, ...patch }));
    setPreview(null);
    setResult(null);
    setConfirmed(false);
  };
  const display = (key: string) => {
    if (key === 'timezone') return mailTimezone;
    const v = values[key];
    return typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v ?? '');
  };
  const previewRequest = async () => {
    const revision = draftRevision.current;
    setBusy(true);
    setResult(null);
    try {
      const r = await previewOperation(kind, requestValues);
      if (draftRevision.current === revision) {
        setPreview(r.data);
        const options = r.data.normalizedBody?.scheduledOffsetOptions;
        if (Array.isArray(options))
          setScheduleOffsets(options.filter((offset): offset is string => typeof offset === 'string'));
      }
    } catch (e: any) {
      notice.error(e, '预览失败');
    } finally {
      setBusy(false);
    }
  };
  const saveDraft = async () => {
    setBusy(true);
    try {
      const r = await saveMailDraft(requestValues);
      setResult((r as any).data ?? r);
      notice.success('草稿已保存');
    } catch (e: any) {
      notice.error(e, '草稿保存失败');
    } finally {
      setBusy(false);
    }
  };
  const submit = async () => {
    if (!preview?.valid || !confirmed) return;
    setBusy(true);
    const revision = draftRevision.current;
    const scheduledAnnouncement = kind === 'announcements' && 'schedule' in requestValues;
    const catalogueMailReward = kind === 'mails' && Boolean(values.rewardAttachment);
    const rememberRequest = scheduledAnnouncement || catalogueMailReward;
    const idem = (rememberRequest && pendingRequestKey.current) || createIdempotencyKey(kind);
    if (rememberRequest) pendingRequestKey.current = idem;
    try {
      const r = await submitOperation(kind, { ...requestValues, confirm: true }, idem);
      const data: any = r.data;
      if (scheduledAnnouncement) {
        setAnnouncementRefresh((value) => value + 1);
      } else if (kind === 'announcements' && data?.operationId) {
        const id = String(data.operationId).split('-').pop() || '';
        if (id) await updateAnnouncementStatus(id, values.action === 'UNPUBLISH' ? 'OFFLINE' : 'PUBLISHED');
      }
      if (rememberRequest) {
        if (draftRevision.current !== revision) return;
        pendingRequestKey.current = null;
      }
      setResult(data);
      setPreview(null);
      setConfirmed(false);
      notice.success('操作已提交');
    } catch (e: any) {
      notice.error(e, '提交失败');
    } finally {
      setBusy(false);
    }
  };
  const downloadCodes = async () => {
    try {
      const response: any = await exportRedeemCodes(String(values.batchName || ''));
      const payload = response.data ?? response;
      const csv = typeof payload === 'string' ? payload : JSON.stringify(payload, null, 2);
      const a = document.createElement('a');
      a.href = URL.createObjectURL(new Blob([csv], { type: 'text/csv' }));
      a.download = 'redeem-codes.csv';
      a.click();
      notice.success('兑换码已导出');
    } catch (e: any) {
      notice.error(e, '导出失败');
    }
  };
  return (
    <>
      <PageTitle title={title} desc={definition.description} />
      {kind === 'redeem-codes' && stats && (
        <div className="stats">
          <Stat
            label="已生成"
            value={String(stats.generated ?? stats.total ?? '—')}
            change="兑换码总数"
            icon={Ticket}
            color="orange"
          />
          <Stat
            label="已核销"
            value={String(stats.redeemed ?? stats.used ?? '—')}
            change="核销数量"
            icon={Activity}
            color="green"
          />
          <button className="outline" onClick={downloadCodes}>
            <Download size={16} />
            导出兑换码
          </button>
        </div>
      )}
      <div className="panel op-form">
        <div className="operation-fields">
          {fields.map((field) =>
            field.key === 'reward' && kind === 'mails' ? (
              <MailRewardEditor
                key={`reward:${mailScope}`}
                environmentId={environmentId}
                attachment={values.rewardAttachment as MailRewardAttachment | undefined}
                json={display(field.key)}
                onAttachment={(rewardAttachment) => updateValues({ rewardAttachment, reward: undefined })}
                onJson={(content) => update(field.key, content)}
                onClear={() => updateValues({ rewardAttachment: undefined, reward: undefined })}
              />
            ) : field.key === 'content' && (kind === 'mails' || kind === 'announcements') ? (
              <OperationContentEditor
                key={field.key}
                label={field.label}
                placeholder={field.placeholder}
                text={display(field.key)}
                blocks={values.contentBlocks as MessageBlock[] | undefined}
                onChange={(content, contentBlocks) => updateValues({ content, contentBlocks })}
              />
            ) : (
              <label key={field.key}>
                {field.label}
                {field.type === 'textarea' ? (
                  <textarea
                    aria-label={field.label}
                    rows={5}
                    value={display(field.key)}
                    placeholder={field.placeholder}
                    onChange={(e) => update(field.key, e.target.value)}
                  />
                ) : field.type === 'select' ? (
                  <select
                    aria-label={field.label}
                    value={display(field.key)}
                    onChange={(e) => update(field.key, e.target.value)}
                  >
                    <option value="">请选择</option>
                    {field.options?.map((option) => (
                      <option key={option} value={option}>
                        {option}
                      </option>
                    ))}
                  </select>
                ) : (
                  <input
                    type={
                      field.type === 'number' ? 'number' : field.type === 'datetime-local' ? 'datetime-local' : 'text'
                    }
                    value={display(field.key)}
                    placeholder={field.placeholder}
                    onChange={(e) => update(field.key, e.target.value)}
                  />
                )}
              </label>
            ),
          )}
          {kind === 'mails' && scheduleOffsets.length > 0 && (
            <label>
              重复时刻的 UTC 偏移
              <select
                value={display('scheduledOffset')}
                onChange={(event) => updateValues({ scheduledOffset: event.target.value || undefined })}
              >
                <option value="">选择偏移</option>
                {scheduleOffsets.map((offset) => (
                  <option key={offset} value={offset}>
                    {offset === 'Z' ? 'UTC' : `UTC${offset}`}
                  </option>
                ))}
              </select>
            </label>
          )}
        </div>
        <div className="op-actions">
          {kind === 'mails' && (
            <button className="outline" disabled={busy} onClick={saveDraft}>
              <Edit3 size={16} />
              保存草稿
            </button>
          )}
          <button className="outline" disabled={busy} onClick={previewRequest}>
            <Eye size={16} />
            预览影响范围
          </button>
          {preview?.valid && (
            <label className="confirm-check">
              <input type="checkbox" checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)} />
              我已核对影响范围并确认执行
            </label>
          )}
          <button className="primary" disabled={busy || !preview?.valid || !confirmed} onClick={submit}>
            <Send size={16} />
            {busy ? '处理中…' : kind === 'announcements' && values.action === 'UNPUBLISH' ? '公告下线' : '确认并提交'}
          </button>
        </div>
        <button className="json-toggle" onClick={() => setShowJson((x) => !x)}>
          {showJson ? '隐藏' : '查看'}请求 JSON
        </button>
        {showJson && <pre className="json-preview">{JSON.stringify(requestValues, null, 2)}</pre>}
        {preview && (
          <div className={'op-preview ' + (preview.valid ? 'valid' : 'invalid')}>
            <b>{preview.valid ? '预览通过' : '预览未通过'}</b>
            {preview.valid && kind === 'mails' && values.targetScope !== 'PLAYER' ? (
              <span>{values.targetScope === 'REGION' ? `目标分区 ${display('region')}` : '目标范围 全服'}</span>
            ) : (
              preview.valid && <span>预计影响 {preview.targetCount} 个目标</span>
            )}
            {kind === 'mails' && preview.valid && preview.normalizedBody?.scheduledAt && (
              <p>计划发送时间（UTC）{preview.normalizedBody.scheduledAt}</p>
            )}
            {kind === 'mails' && preview.valid && values.rewardAttachment && preview.normalizedBody?.reward && (
              <p>
                邮件物品 {preview.normalizedBody.reward.itemId} × {preview.normalizedBody.reward.quantity}
              </p>
            )}
            {kind === 'announcements' && preview.valid && preview.normalizedBody?.schedule && (
              <>
                <p>计划发布时间（UTC）{preview.normalizedBody.schedule.publishAt}</p>
                {preview.normalizedBody.schedule.expireAt && (
                  <p>计划失效时间（UTC）{preview.normalizedBody.schedule.expireAt}</p>
                )}
              </>
            )}
            {preview.valid && Array.isArray(values.contentBlocks) && (
              <pre className="json-preview" aria-label="发送正文">
                {preview.normalizedBody?.content}
              </pre>
            )}
            {preview.errors?.map((x: string) => (
              <p className="error" key={x}>
                {x}
              </p>
            ))}
            {preview.warnings?.map((x: string) => (
              <p className="warning" key={x}>
                {x}
              </p>
            ))}
          </div>
        )}
        {result && (
          <div className="op-result">
            <b>{result.status || 'SUCCESS'}</b>
            <span>{result.message || '操作已保存'}</span>
          </div>
        )}
      </div>
      {kind === 'mails' && <MailSchedulePanel />}
      {kind === 'announcements' && <AnnouncementSchedulePanel refreshKey={announcementRefresh} />}
    </>
  );
}
function DynamicPageRoute() {
  const { pathname } = useLocation();
  const { gameId, environmentId } = useScope();
  return <PublishedRoute key={JSON.stringify([pathname, gameId, environmentId])} route={pathname} />;
}
function PublishedRoute({ route }: { route: string }) {
  const [page, setPage] = useState<PublishedPage | null>(null);
  const [loading, setLoading] = useState(true);
  const { error: showError } = useNotice();
  useEffect(() => {
    const controller = new AbortController();
    getPublishedPage(route, controller.signal)
      .then((snapshot) => {
        if (!controller.signal.aborted) setPage(snapshot);
      })
      .catch((failure) => {
        if (!controller.signal.aborted) showError(failure, '页面加载失败');
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [route, showError]);
  return loading ? (
    <div className="panel">
      <p className="muted">正在加载页面…</p>
    </div>
  ) : page ? (
    <DynamicPageRenderer page={page} />
  ) : (
    <div className="panel dynamic-error">页面不存在</div>
  );
}
function App() {
  const location = useLocation();
  return (
    <Routes>
      <Route path="/login" element={<Login />} />
      <Route
        path="*"
        element={
          <ProtectedRoute>
            <Shell>
              <Routes>
                <Route
                  path="/dashboard"
                  element={
                    <RoutedPage path="/dashboard">
                      <Dashboard />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/players"
                  element={
                    <RoutedPage path="/players">
                      <PlayerDirectoryPage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/players/:id"
                  element={
                    <RoutedPage path="/players">
                      <PlayerProfilePage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/support-tickets"
                  element={
                    <RoutedPage path="/support-tickets">
                      <SupportTicketsPage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/support-tickets/new"
                  element={
                    <RoutedPage path="/support-tickets">
                      <SupportTicketCreatePage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/support-tickets/:id"
                  element={
                    <RoutedPage path="/support-tickets">
                      <SupportTicketDetailPage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/users"
                  element={
                    <RoutedPage path="/users">
                      <UsersPage PageTitle={PageTitle} />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/tasks"
                  element={
                    <RoutedPage path="/tasks">
                      <TasksPage PageTitle={PageTitle} />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/scheduled-jobs"
                  element={
                    <RoutedPage path="/scheduled-jobs">
                      <Suspense fallback={<p role="status">正在加载任务工作台…</p>}>
                        <ExecutionHubPage kind="schedules" />
                      </Suspense>
                    </RoutedPage>
                  }
                />

                <Route
                  path="/approvals"
                  element={
                    <RoutedPage path="/approvals">
                      <ApprovalsPage PageTitle={PageTitle} />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/export-approvals"
                  element={
                    <RoutedPage path="/export-approvals">
                      <ExportApprovalsPage PageTitle={PageTitle} />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/mail"
                  element={
                    <RoutedPage path="/mail">
                      <OperationPage kind="mails" title="邮件管理" />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/notices"
                  element={
                    <RoutedPage path="/notices">
                      <OperationPage kind="announcements" title="公告管理" />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/codes"
                  element={
                    <RoutedPage path="/codes">
                      <ScopedRedeemCodeManagementPage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/servers"
                  element={
                    <RoutedPage path="/servers">
                      <ServerManagementPage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/audit"
                  element={
                    <RoutedPage path="/audit">
                      <Listing kind="audit" title="审计日志" desc="记录所有管理操作，确保系统安全" />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/integrations"
                  element={
                    <RoutedPage path="/integrations">
                      <ResourceAdmin resource="integrations" />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/secrets"
                  element={
                    <RoutedPage path="/secrets">
                      <ResourceAdmin resource="secrets" />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/data-sources"
                  element={
                    <RoutedPage path="/data-sources">
                      <>
                        <Suspense fallback={<p role="status">正在加载数据接入…</p>}>
                          <DataPlatformPage />
                        </Suspense>
                      </>
                    </RoutedPage>
                  }
                />
                <Route
                  path="/sdk-integrations"
                  element={
                    <RoutedPage path="/sdk-integrations">
                      <ResourceAdmin resource="sdk-integrations" />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/api-definitions"
                  element={
                    <RoutedPage path="/api-definitions">
                      <ResourceAdmin resource="api-definitions" />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/api-parameters"
                  element={
                    <RoutedPage path="/api-parameters">
                      <ResourceAdmin resource="parameters" />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/module-bindings"
                  element={
                    <RoutedPage path="/module-bindings">
                      <ResourceAdmin resource="bindings" />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/pages"
                  element={
                    <RoutedPage path="/pages">
                      <PageAdmin />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/analytics"
                  element={
                    <RoutedPage path="/analytics">
                      <AnalyticsDashboard />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/games"
                  element={
                    <RoutedPage path="/games">
                      <EnterpriseGamesPage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/resources"
                  element={
                    <RoutedPage path="/resources">
                      <ResourceRegistryPage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/queries"
                  element={
                    <RoutedPage path="/queries">
                      <Suspense fallback={<p role="status">正在加载查询工作台…</p>}>
                        <QueryWorkspacePage />
                      </Suspense>
                    </RoutedPage>
                  }
                />
                <Route
                  path="/commands"
                  element={
                    <RoutedPage path="/commands">
                      <CommandCenterPage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/exports"
                  element={
                    <RoutedPage path="/exports">
                      <Suspense fallback={<p role="status">正在加载导出工作台…</p>}>
                        <ExecutionHubPage kind="exports" />
                      </Suspense>
                    </RoutedPage>
                  }
                />
                <Route
                  path="/workflows"
                  element={
                    <RoutedPage path="/workflows">
                      <WorkflowStudioPage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/connectors"
                  element={
                    <RoutedPage path="/connectors">
                      <ConnectorsPage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/tenant-settings"
                  element={
                    <RoutedPage path="/tenant-settings">
                      <TenantSettingsPage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/security-governance"
                  element={
                    <RoutedPage path="/security-governance">
                      <SecurityGovernancePage />
                    </RoutedPage>
                  }
                />
                <Route
                  path="/mutations"
                  element={
                    <RoutedPage path="/mutations">
                      <OperationPage kind="data-mutations" title="数据修改" />
                    </RoutedPage>
                  }
                />
                <Route
                  path="*"
                  element={
                    <RoutedPage path={location.pathname}>
                      <DynamicPageRoute />
                    </RoutedPage>
                  }
                />
              </Routes>
            </Shell>
          </ProtectedRoute>
        }
      />
    </Routes>
  );
}
export default function Root() {
  return (
    <BrowserRouter>
      <AuthProvider>
        <ScopeProvider>
          <NoticeProvider>
            <ThemeProvider>
              <App />
            </ThemeProvider>
          </NoticeProvider>
        </ScopeProvider>
      </AuthProvider>
    </BrowserRouter>
  );
}
