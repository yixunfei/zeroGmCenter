import { apiClient } from './apiClient';
import type { ReadResult } from './dataPlatform/types';

export type AdminResource =
  | 'integrations'
  | 'secrets'
  | 'data-sources'
  | 'sdk-integrations'
  | 'api-definitions'
  | 'pages'
  | 'parameters'
  | 'bindings';
export type AdminRecord = Record<string, unknown> & {
  id?: string | number;
  name?: string;
  title?: string;
  status?: string;
  description?: string;
};
export type PageDefinition = AdminRecord & {
  id: number;
  pageKey: string;
  moduleKey: string;
  name: string;
  route: string;
  configJson: string;
  enabled: boolean;
  published: boolean;
  version: number;
  draftRevision?: number;
  activeRevision?: number;
};
export type PageRelease = { id: number; status: string; lastError?: string };
export type PageRevision = {
  revision: number;
  stage: string;
  createdAt: string;
  createdBy?: string;
  publishedAt?: string;
};
export type PageRevisionChanges = Record<string, { from: unknown; to: unknown }>;
export type PublishedPage = Pick<PageDefinition, 'id' | 'name' | 'moduleKey' | 'configJson' | 'route'> & {
  revision?: number;
};
export type AnalyticsQuery = {
  from: string;
  to: string;
  granularity?: 'day' | 'week' | 'month';
  channel?: string;
  region?: string;
  funnel?: string;
};
export type AnalyticsEndpoint = 'overview' | 'retention' | 'revenue' | 'conversion' | 'cohort';
export type AnalyticsResponse = { success?: boolean; data?: unknown } & Record<string, unknown>;

const unwrap = <T>(response: { data?: T } | T): T =>
  response && typeof response === 'object' && 'data' in response ? (response as { data: T }).data : (response as T);
const resourcePath: Record<AdminResource, string> = {
  integrations: 'config/remote-connections',
  secrets: 'config/secret-references',
  'data-sources': 'config/data-sources',
  'sdk-integrations': 'config/sdk-integrations',
  'api-definitions': 'config/api-definitions',
  pages: 'config/page-definitions',
  parameters: 'config/api-parameters',
  bindings: 'config/module-api-bindings',
};
export async function listAdmin<T extends AdminRecord = AdminRecord>(resource: AdminResource): Promise<T[]> {
  const response = await apiClient<{ data?: T[] | { items?: T[] } }>(`/api/admin/${resourcePath[resource]}`);
  const value = unwrap(response);
  return Array.isArray(value) ? value : (value as { items?: T[] })?.items || [];
}
export async function saveAdmin<T extends AdminRecord = AdminRecord>(
  resource: AdminResource,
  values: AdminRecord,
  id?: string | number,
  signal?: AbortSignal,
) {
  const path = resourcePath[resource];
  return apiClient<{ data: T }>(`/api/admin/${path}${id ? `/${id}` : ''}`, {
    method: id ? 'PUT' : 'POST',
    body: JSON.stringify(values),
    signal,
  });
}
export async function deleteAdmin(resource: AdminResource, id: string | number) {
  return apiClient(`/api/admin/${resourcePath[resource]}/${id}`, { method: 'DELETE' });
}
export async function testConnection(id: string | number) {
  return apiClient(`/api/admin/config/remote-connections/${id}/test`, { method: 'POST' });
}

export async function listOperations(kind: 'mails' | 'announcements' | 'redeem-codes' | 'regions') {
  const response = await apiClient<{ data?: unknown[] }>(`/api/operations/${kind}`);
  const value = unwrap(response);
  return Array.isArray(value) ? value : (value as { items?: unknown[] })?.items || [];
}
export async function getAuditLogs() {
  const response = await apiClient<{ data?: unknown[] }>('/api/audit-logs');
  const value = unwrap(response);
  return Array.isArray(value) ? value : [];
}

export async function publishAdmin(resource: AdminResource, id: string | number) {
  return apiClient(`/api/admin/${resourcePath[resource]}/${id}/publish`, { method: 'POST' });
}
export async function toggleAdmin(resource: AdminResource, id: string | number, enabled: boolean) {
  return apiClient(`/api/admin/${resourcePath[resource]}/${id}/enable?enabled=${enabled}`, { method: 'POST' });
}

const pageAdminPath = (id: number) => `/api/admin/${resourcePath.pages}/${id}`;
export async function submitPageRelease(page: PageDefinition, key: string, revision?: number, signal?: AbortSignal) {
  const action = revision === undefined ? 'publish' : `rollback/${revision}`;
  return unwrap(
    await apiClient<{ data: PageRelease }>(`${pageAdminPath(page.id)}/${action}?version=${page.version}`, {
      method: 'POST',
      headers: { 'Idempotency-Key': key },
      signal,
    }),
  );
}
export async function getPageRelease(id: number, commandId: number, signal?: AbortSignal) {
  return unwrap(await apiClient<{ data: PageRelease }>(`${pageAdminPath(id)}/releases/${commandId}`, { signal }));
}
export async function listPageRevisions(id: number, signal?: AbortSignal) {
  return unwrap(await apiClient<{ data: PageRevision[] }>(`${pageAdminPath(id)}/revisions`, { signal }));
}
export async function getPageRevisionChanges(id: number, from: number, to: number, signal?: AbortSignal) {
  const result = unwrap(
    await apiClient<{ data: { changes: PageRevisionChanges } }>(`${pageAdminPath(id)}/diff?from=${from}&to=${to}`, {
      signal,
    }),
  );
  return result.changes;
}

export async function getAnalytics(endpoint: AnalyticsEndpoint, query: AnalyticsQuery) {
  const params = new URLSearchParams();
  Object.entries(query).forEach(([key, value]) => {
    if (value) params.set(key, value);
  });
  return apiClient<AnalyticsResponse>(`/api/analytics/${endpoint}?${params.toString()}`);
}
export async function executeDataSource(
  id: string | number,
  parameters: Record<string, unknown>,
  signal?: AbortSignal,
) {
  return unwrap(
    await apiClient<{ data: unknown }>(`/api/data-sources/${id}/execute`, {
      method: 'POST',
      body: JSON.stringify(parameters),
      signal,
    }),
  );
}
export async function getDashboardSummary() {
  return apiClient<{ data?: Record<string, unknown> }>('/api/dashboard/summary');
}
export async function getPublishedPage(route: string, signal?: AbortSignal) {
  return unwrap(
    await apiClient<{ data: PublishedPage }>(`/api/pages/by-route?route=${encodeURIComponent(route)}`, { signal }),
  );
}
export async function runPageQuery(
  route: string,
  revision: number,
  componentId: string,
  values: Record<string, unknown>,
  signal?: AbortSignal,
) {
  return (
    await apiClient<{ data: ReadResult }>('/api/pages/query', {
      method: 'POST',
      body: JSON.stringify({ route, revision, componentId, values }),
      signal,
    })
  ).data;
}
export async function readModule(moduleKey: string, parameters: Record<string, unknown>, signal?: AbortSignal) {
  return unwrap(
    await apiClient<{ data: unknown }>(`/api/modules/${encodeURIComponent(moduleKey)}/read`, {
      method: 'POST',
      body: JSON.stringify({ parameters }),
      signal,
    }),
  );
}
export async function executeModule(
  moduleKey: string,
  parameters: Record<string, unknown>,
  idempotencyKey?: string,
  signal?: AbortSignal,
) {
  return unwrap(
    await apiClient<{ data: unknown }>(`/api/modules/${encodeURIComponent(moduleKey)}/execute`, {
      method: 'POST',
      headers: idempotencyKey ? { 'X-Idempotency-Key': idempotencyKey } : undefined,
      body: JSON.stringify({ parameters }),
      signal,
    }),
  );
}
export async function getDataSourceConnectors() {
  return unwrap(await apiClient<{ data?: Record<string, unknown>[] }>('/api/data-sources/connectors'));
}
export async function listDataSourceRoutes(
  query: { gameId?: number; environmentId?: number; zoneId?: number; purpose?: string } = {},
) {
  const params = new URLSearchParams();
  Object.entries(query).forEach(([key, value]) => {
    if (value != null && value !== '') params.set(key, String(value));
  });
  return unwrap(await apiClient<{ data?: Record<string, unknown>[] }>(`/api/data-sources/routes?${params.toString()}`));
}
export async function saveDataSourceRoute(values: Record<string, unknown>, id?: string | number) {
  return apiClient(`/api/data-sources/routes${id ? `/${id}` : ''}`, {
    method: id ? 'PUT' : 'POST',
    body: JSON.stringify(values),
  });
}
export async function toggleDataSourceRoute(id: string | number, enabled: boolean) {
  return apiClient(`/api/data-sources/routes/${id}/enable?enabled=${enabled}`, { method: 'POST' });
}
export async function deleteDataSourceRoute(id: string | number) {
  return apiClient(`/api/data-sources/routes/${id}`, { method: 'DELETE' });
}
export async function testDataSourceRoute(id: string | number) {
  return apiClient(`/api/data-sources/routes/${id}/test`, { method: 'POST' });
}
export async function previewRedeemCodeImport(csv: string, metadata: Record<string, unknown>) {
  return unwrap(
    await apiClient<{ data?: Record<string, unknown> }>('/api/redeem-codes/batches/import/preview', {
      method: 'POST',
      body: JSON.stringify({ csv, metadata }),
    }),
  );
}
export async function importRedeemCodes(csv: string, metadata: Record<string, unknown>, idempotencyKey: string) {
  return apiClient('/api/redeem-codes/batches/import', {
    method: 'POST',
    headers: { 'Idempotency-Key': idempotencyKey },
    body: JSON.stringify({ csv, metadata }),
  });
}
export async function approveRedeemCodeBatch(id: string | number) {
  return apiClient(`/api/redeem-codes/batches/${id}/approve`, { method: 'POST' });
}
export async function rejectRedeemCodeBatch(id: string | number, reason: string) {
  return apiClient(`/api/redeem-codes/batches/${id}/reject`, { method: 'POST', body: JSON.stringify({ reason }) });
}
export async function extendRedeemCodeBatch(id: string | number, expiresAt: string) {
  return apiClient(`/api/redeem-codes/batches/${id}/extend`, { method: 'POST', body: JSON.stringify({ expiresAt }) });
}
export async function getRedeemCodeBatchStats(id: string | number) {
  return unwrap(await apiClient<{ data?: Record<string, unknown> }>(`/api/redeem-codes/batches/${id}/stats`));
}
export async function exportRedeemCodeBatch(id: string | number) {
  return apiClient(`/api/operations/redeem-codes/batches/${id}/export`);
}
