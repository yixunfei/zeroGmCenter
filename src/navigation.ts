export type NavigationGroup = '运营' | '配置与接入' | '平台' | '分析与安全';
export type RouteAccess = { roles?: string[]; permissions?: string[] };
export const ROUTE_ACCESS: Record<string, RouteAccess> = {
  '/dashboard': { roles: ['ADMIN', 'OPERATOR', 'VIEWER', 'APPROVER'] },
  '/players': { roles: ['ADMIN', 'OPERATOR', 'VIEWER', 'APPROVER'] },
  '/support-tickets': { permissions: ['support:read'] },
  '/users': { roles: ['ADMIN'] },
  '/approvals': { roles: ['ADMIN', 'APPROVER', 'OPERATOR'] },
  '/export-approvals': { permissions: ['export:approve'] },
  '/scheduled-jobs': { roles: ['ADMIN', 'OPERATOR'], permissions: ['config:read'] },
  '/tasks': { roles: ['ADMIN', 'APPROVER', 'OPERATOR'] },
  '/mail': { roles: ['ADMIN', 'OPERATOR'] },
  '/notices': { roles: ['ADMIN', 'OPERATOR'] },
  '/codes': { roles: ['ADMIN', 'OPERATOR', 'APPROVER'] },
  '/servers': { roles: ['ADMIN', 'OPERATOR'] },
  '/mutations': { roles: ['ADMIN', 'OPERATOR'] },
  '/audit': { roles: ['ADMIN', 'OPERATOR', 'VIEWER', 'APPROVER'] },
  '/integrations': { roles: ['ADMIN', 'OPERATOR'] },
  '/secrets': { roles: ['ADMIN', 'OPERATOR'] },
  '/data-sources': { roles: ['ADMIN', 'OPERATOR'] },
  '/sdk-integrations': { roles: ['ADMIN', 'OPERATOR'] },
  '/api-definitions': { roles: ['ADMIN', 'OPERATOR'] },
  '/api-parameters': { roles: ['ADMIN', 'OPERATOR'] },
  '/module-bindings': { roles: ['ADMIN', 'OPERATOR'] },
  '/pages': { roles: ['ADMIN', 'OPERATOR'] },
  '/games': { roles: ['ADMIN'] },
  '/resources': { roles: ['ADMIN', 'OPERATOR', 'VIEWER'] },
  '/queries': { roles: ['ADMIN', 'OPERATOR', 'VIEWER'] },
  '/commands': { roles: ['ADMIN', 'OPERATOR', 'APPROVER'] },
  '/exports': { roles: ['ADMIN', 'OPERATOR', 'APPROVER'] },
  '/workflows': { permissions: ['workflow:read'] },
  '/connectors': { roles: ['ADMIN', 'OPERATOR', 'VIEWER'] },
  '/tenant-settings': { roles: ['ADMIN'] },
  '/security-governance': { roles: ['ADMIN'] },
  '/analytics': { roles: ['ADMIN', 'OPERATOR', 'VIEWER'] },
};
export function routeAccess(pathname: string): RouteAccess | undefined {
  const exact = ROUTE_ACCESS[pathname];
  if (exact) return exact;
  const match = Object.keys(ROUTE_ACCESS).find((path) => pathname.startsWith(`${path}/`));
  return match ? ROUTE_ACCESS[match] : undefined;
}

export type NavigationItem = {
  path: string;
  label: string;
  group: NavigationGroup;
  key: string;
  roles?: string[];
};

export const NAVIGATION_GROUPS: { label: NavigationGroup; items: string[] }[] = [
  {
    label: '运营',
    items: [
      'dashboard',
      'players',
      'support-tickets',
      'users',
      'tasks',
      'scheduled-jobs',
      'approvals',
      'export-approvals',
      'mails',
      'announcements',
      'redeem-codes',
      'regions',
      'data-mutations',
    ],
  },
  {
    label: '配置与接入',
    items: [
      'connections',
      'secrets',
      'data-sources',
      'sdk-integrations',
      'api-definitions',
      'api-parameters',
      'module-bindings',
      'pages',
      'resource',
      'query',
      'command',
      'export',
      'workflow',
      'connector',
    ],
  },
  { label: '平台', items: ['platform'] },
  { label: '分析与安全', items: ['analytics', 'audit', 'security'] },
];

const routeKeys: Record<string, string> = {
  mail: 'mails',
  notices: 'announcements',
  codes: 'redeem-codes',
  servers: 'regions',
  mutations: 'data-mutations',
  integrations: 'connections',
  billing: 'billing',
  usage: 'billing',
  licensing: 'billing',
  'security-governance': 'security',
  'tenant-settings': 'platform',
  games: 'platform',
  environments: 'platform',
  teams: 'platform',
  quotas: 'platform',
  resources: 'resource',
  releases: 'resource',
  queries: 'query',
  exports: 'export',
  commands: 'command',
  workflows: 'workflow',
  connectors: 'connector',
  fields: 'security',
};

export function navigationKey(path: string): string {
  const route = path.replace(/^\//, '');
  return routeKeys[route] || route;
}

export function navigationGroup(key: string): NavigationGroup {
  return NAVIGATION_GROUPS.find((group) => group.items.includes(key))?.label || '运营';
}
