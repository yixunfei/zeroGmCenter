import { apiClient } from './apiClient';

export type PlatformGame = {
  id: number;
  tenantId: number;
  gameKey: string;
  name: string;
  packageName?: string;
  platforms?: string;
  defaultRegion?: string;
  status: string;
  iconUrl?: string;
  enabled: boolean;
  version: number;
};
export type PlatformEnvironment = {
  id: number;
  tenantId: number;
  gameId: number;
  environmentKey: string;
  name: string;
  stage: 'DEV' | 'STAGING' | 'PROD' | string;
  status: string;
  dataSourceId?: number;
  playerLookupBindingId?: number | null;
  playerAssetsBindingId?: number | null;
  playerItemGrantCommandKey?: string | null;
  playerItemCatalogueBindingId?: number | null;
  playerItemGrantMaxQuantity?: number | null;
  playerItemGrantReceiptBindingId?: number | null;
  playerStatusCommandKey?: string | null;
  playerStatusReceiptBindingId?: number | null;
  playerChatCommandKey?: string | null;
  playerChatReceiptBindingId?: number | null;
  playerKickCommandKey?: string | null;
  playerKickReceiptBindingId?: number | null;
  maintenanceWindow?: string;
  settingsJson?: string;
  enabled?: boolean;
  version: number;
};
export type TenantQuota = {
  id: number;
  tenantId: number;
  quotaKey: string;
  limitValue: number;
  usedValue: number;
  enforced: boolean;
};
export type TenantProfile = {
  id: number;
  tenantKey: string;
  name: string;
  status: string;
  lifecycleState: 'ACTIVE' | 'READ_ONLY' | 'SUSPENDED' | 'ARCHIVED' | string;
  timezone: string;
  locale: string;
  currency: string;
  dataRegion: string;
  planKey: string;
  version: number;
};

const unwrap = <T>(value: { data?: T } | T): T =>
  value && typeof value === 'object' && 'data' in value ? (value as { data: T }).data : (value as T);

export async function getTenantProfile(): Promise<TenantProfile> {
  return unwrap(await apiClient<{ data?: TenantProfile }>('/api/admin/platform/tenant'));
}
export async function updateTenantProfile(values: Partial<TenantProfile>) {
  return apiClient('/api/admin/platform/tenant', { method: 'PUT', body: JSON.stringify(values) });
}
export async function transitionTenant(state: TenantProfile['lifecycleState'], reason?: string) {
  return apiClient('/api/admin/platform/tenant/state', {
    method: 'POST',
    body: JSON.stringify({ state, reason }),
  });
}
export async function listGames(): Promise<PlatformGame[]> {
  return unwrap(await apiClient<{ data?: PlatformGame[] }>('/api/admin/platform/games'));
}
export type WorkspaceGame = Pick<PlatformGame, 'id' | 'name'>;
export async function listQueryWorkspaceGames(): Promise<WorkspaceGame[]> {
  return unwrap(
    await apiClient<{ data?: WorkspaceGame[] }>('/api/data-platform/read/workspace-games?includeReports=true'),
  );
}
export async function createGame(values: Partial<PlatformGame>) {
  return apiClient('/api/admin/platform/games', { method: 'POST', body: JSON.stringify(values) });
}
export async function updateGame(id: number, values: Partial<PlatformGame>) {
  return apiClient(`/api/admin/platform/games/${id}`, { method: 'PUT', body: JSON.stringify(values) });
}
export async function listEnvironments(gameId?: number): Promise<PlatformEnvironment[]> {
  const query = gameId == null ? '' : `?gameId=${encodeURIComponent(gameId)}`;
  return unwrap(await apiClient<{ data?: PlatformEnvironment[] }>(`/api/admin/platform/environments${query}`));
}
export async function createEnvironment(gameId: number, values: Partial<PlatformEnvironment>) {
  return apiClient(`/api/admin/platform/games/${gameId}/environments`, {
    method: 'POST',
    body: JSON.stringify(values),
  });
}
export async function updateEnvironment(id: number, values: Partial<PlatformEnvironment>) {
  return apiClient<{ data: PlatformEnvironment }>(`/api/admin/platform/environments/${id}`, {
    method: 'PUT',
    body: JSON.stringify(values),
  });
}
export async function listQuotas(): Promise<TenantQuota[]> {
  return unwrap(await apiClient<{ data?: TenantQuota[] }>('/api/admin/platform/quotas'));
}
export async function setQuota(key: string, limit: number, enforced = true) {
  return apiClient(`/api/admin/platform/quotas/${encodeURIComponent(key)}`, {
    method: 'PUT',
    body: JSON.stringify({ limit, enforced }),
  });
}
