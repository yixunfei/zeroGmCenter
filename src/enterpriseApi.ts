import { apiClient } from './apiClient';

export type ResourceDefinition = {
  id: number;
  tenantId: number;
  resourceKey: string;
  kind: string;
  scope: string;
  gameId?: number;
  environmentId?: number;
  schemaJson: string;
  capabilitiesJson?: string;
  permissionsJson?: string;
  uiJson?: string;
  status: 'DRAFT' | 'VALIDATING' | 'PUBLISHED' | 'ACTIVE' | 'RETIRED' | string;
  activeVersionId?: number;
  version: number;
  updatedAt: string;
};
export type ResourceVersion = {
  id: number;
  resourceId: number;
  versionNumber: number;
  status: string;
  schemaJson: string;
  contentHash: string;
  changeNote?: string;
  createdAt: string;
  publishedAt?: string;
};
export type QueryDefinition = {
  id: number;
  queryKey: string;
  name: string;
  sourceKind: string;
  sourceRef: string;
  definitionJson: string;
  status: string;
  version: number;
};
export type QueryPage = {
  columns: string[];
  rows: Record<string, unknown>[];
  total: number;
  page: number;
  pageSize: number;
  aggregates: Record<string, unknown>[];
  cached: boolean;
};
export type CommandDefinition = {
  id: number;
  commandKey: string;
  name: string;
  category?: string;
  riskLevel: string;
  inputSchemaJson: string;
  targetSpecJson?: string;
  previewSpecJson?: string;
  executorKind: string;
  executorRef?: string;
  approvalRequired: boolean;
  idempotent: boolean;
  requiresPermission?: string;
  status: string;
  version: number;
};
export type CommandPreview = {
  valid: boolean;
  targetKind: string;
  targetCount: number;
  riskLevel: string;
  approvalRequired: boolean;
  errors: string[];
  warnings: string[];
  destinationStamp?: string;
};
export type CommandTaskStatus = {
  id: number;
  idText?: string;
  status: string;
  commandKey?: string;
  commandVersion?: number;
  operatorName?: string;
  gameId?: number;
  environmentId?: number;
  zoneId?: number;
  targetCount?: number;
  succeededItems?: number;
  failedItems?: number;
  resultMessage?: string;
  reviewReason?: string;
  impact?: Record<string, string | number | boolean>;
  operationId?: string;
  canReconcilePlayerStatus?: boolean;
  canReconcileItemGrant?: boolean;
  itemGrantBatchId?: number | null;
  itemGrantBatchIdText?: string | null;
};
export type ExportJob = {
  requestedBy?: string;
  failureReason?: string;
  id: number;
  queryKey: string;
  format: string;
  status: string;
  approvalState: string;
  rowCount: number;
  objectKey?: string;
  downloadToken?: string;
  tokenExpiresAt?: string;
};

const unwrap = <T>(value: { data?: T } | T): T =>
  value && typeof value === 'object' && 'data' in value ? (value as { data: T }).data : (value as T);

export async function listResourceDefinitions(): Promise<ResourceDefinition[]> {
  return unwrap(await apiClient<{ data?: ResourceDefinition[] }>('/api/resources'));
}
export async function createResourceDefinition(values: Record<string, unknown>) {
  return apiClient('/api/resources', { method: 'POST', body: JSON.stringify(values) });
}
export async function updateResourceDefinition(id: number, values: Record<string, unknown>) {
  return apiClient(`/api/resources/${id}`, { method: 'PUT', body: JSON.stringify(values) });
}
export async function validateResourceDefinition(id: number) {
  return apiClient(`/api/resources/${id}/validate`);
}
export async function listResourceVersions(id: number): Promise<ResourceVersion[]> {
  return unwrap(await apiClient<{ data?: ResourceVersion[] }>(`/api/resources/${id}/versions`));
}
export async function diffResourceDefinition(id: number, from: number, to: number) {
  return apiClient(`/api/resources/${id}/diff?from=${from}&to=${to}`);
}
export async function publishResourceDefinition(id: number, changeNote?: string) {
  return apiClient(`/api/resources/${id}/publish`, {
    method: 'POST',
    body: JSON.stringify({ changeNote }),
  });
}
export async function rollbackResourceDefinition(id: number, version: number) {
  return apiClient(`/api/resources/${id}/rollback?version=${version}`, { method: 'POST' });
}
export async function exportResourcePackage(ids?: number[]) {
  const query = ids?.length ? `?${ids.map((id) => `ids=${encodeURIComponent(id)}`).join('&')}` : '';
  return apiClient(`/api/resources/packages/export${query}`);
}
export async function importResourcePackage(manifest: Record<string, unknown>, dryRun = true) {
  return apiClient(`/api/resources/packages/import?dryRun=${dryRun}`, {
    method: 'POST',
    body: JSON.stringify(manifest),
  });
}

export async function listSelfServiceQueryCatalog() {
  return unwrap(await apiClient<{ data?: QueryCatalog[] }>('/api/self-service/queries/catalog'));
}
export async function runSelfServiceQuery(key: string, values: Record<string, unknown>) {
  return unwrap(
    await apiClient(`/api/self-service/queries/${encodeURIComponent(key)}/run`, {
      method: 'POST',
      body: JSON.stringify(values),
    }),
  );
}
export async function requestSelfServiceExport(key: string, values: Record<string, unknown>) {
  return unwrap(
    await apiClient(`/api/self-service/queries/${encodeURIComponent(key)}/export`, {
      method: 'POST',
      body: JSON.stringify(values),
    }),
  );
}
export async function previewFederatedQuery(values: Record<string, unknown>) {
  return unwrap(
    await apiClient('/api/self-service/federated/preview', { method: 'POST', body: JSON.stringify(values) }),
  );
}
export async function runFederatedQuery(values: Record<string, unknown>) {
  return unwrap(await apiClient('/api/self-service/federated/run', { method: 'POST', body: JSON.stringify(values) }));
}
export async function listQueryDefinitions(): Promise<QueryDefinition[]> {
  return unwrap(await apiClient<{ data?: QueryDefinition[] }>('/api/queries/definitions'));
}

export type QueryCatalogField = {
  name: string;
  type: string;
  filterable: boolean;
  sortable: boolean;
  exportable: boolean;
  aggregatable: boolean;
};
export type QueryCatalog = { key: string; label: string; fields: QueryCatalogField[]; operators: string[] };
export async function listQueryCatalog(): Promise<QueryCatalog[]> {
  return unwrap(await apiClient<{ data?: QueryCatalog[] }>('/api/queries/catalog'));
}
export async function saveQueryView(queryKey: string, values: Record<string, unknown>, shared = false) {
  return apiClient(`/api/queries/${encodeURIComponent(queryKey)}/views?shared=${shared}`, {
    method: 'POST',
    body: JSON.stringify(values),
  });
}

export async function saveQueryDefinition(values: Record<string, unknown>) {
  return apiClient('/api/queries/definitions', { method: 'POST', body: JSON.stringify(values) });
}
export async function listServers(gameId?: number, environmentId?: number) {
  const params = new URLSearchParams();
  if (gameId != null) params.set('gameId', String(gameId));
  if (environmentId != null) params.set('environmentId', String(environmentId));
  return unwrap(await apiClient<{ data?: Record<string, unknown>[] }>(`/api/servers?${params.toString()}`));
}
export async function searchServerOptions(search: string, signal: AbortSignal) {
  const query = new URLSearchParams({ search });
  return unwrap(await apiClient<{ data: { id: string; name: string }[] }>(`/api/servers/options?${query}`, { signal }));
}
export async function searchGameItemOptions(module: string, search: string, signal: AbortSignal) {
  const query = new URLSearchParams({ module, search });
  return unwrap(
    await apiClient<{ data: { id: string; name: string }[] }>(`/api/game-items/options?${query}`, { signal }),
  );
}
export async function saveServer(values: Record<string, unknown>, id?: number) {
  return apiClient(`/api/servers${id ? `/${id}` : ''}`, { method: id ? 'PUT' : 'POST', body: JSON.stringify(values) });
}
export type ServerImportDraft = { environmentId: number; text: string };
export type ServerImportPreview = {
  valid: boolean;
  stamp: string | null;
  rows: {
    line: number;
    name: string;
    region: string;
    capacity: number;
    tags: string;
    sortOrder: number;
    error: string | null;
  }[];
};
export async function previewServerImport(draft: ServerImportDraft, signal: AbortSignal) {
  return unwrap(
    await apiClient<{ data: ServerImportPreview }>('/api/servers/imports/preview', {
      method: 'POST',
      body: JSON.stringify(draft),
      signal,
    }),
  );
}
export async function applyServerImport(draft: ServerImportDraft, stamp: string, signal: AbortSignal) {
  return unwrap(
    await apiClient<{ data: { createdIds: number[] } }>('/api/servers/imports', {
      method: 'POST',
      body: JSON.stringify({ draft, stamp }),
      signal,
    }),
  );
}
export type ServerMaintenanceDraft = {
  timeZone: string;
  startLocal: string;
  endLocal: string;
  startOffset?: string;
  endOffset?: string;
};
export type ServerMaintenanceEndpoint = { instant: string | null; offsetOptions: string[]; error: string | null };
export type ServerMaintenancePreview = {
  start: ServerMaintenanceEndpoint;
  end: ServerMaintenanceEndpoint;
  error: string | null;
  valid: boolean;
};
export async function previewServerMaintenance(id: number, draft: ServerMaintenanceDraft, signal: AbortSignal) {
  return unwrap(
    await apiClient<{ data: ServerMaintenancePreview }>(`/api/servers/${id}/maintenance-window/preview`, {
      method: 'POST',
      body: JSON.stringify(draft),
      signal,
    }),
  );
}
export async function saveServerMaintenance(
  id: number,
  version: number,
  window: ServerMaintenanceDraft,
  signal: AbortSignal,
) {
  await apiClient(`/api/servers/${id}/maintenance-window`, {
    method: 'PUT',
    body: JSON.stringify({ version, window }),
    signal,
  });
}
export async function clearServerMaintenance(id: number, version: number, signal: AbortSignal) {
  await apiClient(`/api/servers/${id}/maintenance-window?version=${version}`, { method: 'DELETE', signal });
}
export const serverBindingLabels = {
  primaryDataSourceId: '主数据源',
  backupDataSourceId: '备用数据源',
  primaryApiBindingId: '主探测 API',
  backupApiBindingId: '备用探测 API',
} as const;
export type ServerBindings = Record<keyof typeof serverBindingLabels, number | null>;
export type ServerBindingPlan = {
  version: number;
  current: ServerBindings;
  proposed: ServerBindings;
  resetsObservation: boolean;
  changed: boolean;
};
export async function previewServerBindings(id: number, values: ServerBindings): Promise<ServerBindingPlan> {
  return unwrap(
    await apiClient<{ data: ServerBindingPlan }>(`/api/servers/${id}/bindings/preview`, {
      method: 'POST',
      body: JSON.stringify(values),
    }),
  );
}
export type ServerBindingCheck = { binding: keyof ServerBindings; reachable: boolean };
export async function checkProposedServerBindings(id: number, plan: ServerBindingPlan, signal: AbortSignal) {
  return unwrap(
    await apiClient<{ data: { version: number; checks: ServerBindingCheck[] } }>(`/api/servers/${id}/bindings/check`, {
      method: 'POST',
      body: JSON.stringify({ version: plan.version, proposed: plan.proposed }),
      signal,
    }),
  );
}
export async function setServerStatus(id: number, status: string) {
  return apiClient(`/api/servers/${id}/status`, { method: 'POST', body: JSON.stringify({ status }) });
}
export async function setServerRecommended(id: number, value: boolean) {
  return apiClient(`/api/servers/${id}/recommend?value=${value}`, { method: 'POST' });
}
export async function setServerOrder(id: number, sortOrder: number) {
  return apiClient(`/api/servers/${id}/order`, { method: 'POST', body: JSON.stringify({ sortOrder }) });
}
export async function checkServerHealth(id: number) {
  return apiClient(`/api/servers/${id}/health`, { method: 'POST' });
}
export async function toggleServer(id: number, enabled: boolean) {
  return apiClient(`/api/servers/${id}/enable?enabled=${enabled}`, { method: 'POST' });
}

export async function runQuery(queryKey: string, values: Record<string, unknown>): Promise<QueryPage> {
  return unwrap(
    await apiClient<{ data?: QueryPage }>(`/api/queries/${encodeURIComponent(queryKey)}/run`, {
      method: 'POST',
      body: JSON.stringify(values),
    }),
  );
}
export async function explainQuery(queryKey: string) {
  return apiClient(`/api/queries/${encodeURIComponent(queryKey)}/explain`);
}

export async function listCommandDefinitions(signal?: AbortSignal): Promise<CommandDefinition[]> {
  return unwrap(await apiClient<{ data?: CommandDefinition[] }>('/api/commands/definitions', { signal }));
}
export async function saveCommandDefinition(values: Record<string, unknown>) {
  return apiClient('/api/commands/definitions', { method: 'POST', body: JSON.stringify(values) });
}
export async function previewCommand(
  commandKey: string,
  payload: Record<string, unknown>,
  version?: number,
  signal?: AbortSignal,
) {
  const query = version === undefined ? '' : `?version=${version}`;
  return apiClient<{ data: CommandPreview }>(`/api/commands/${encodeURIComponent(commandKey)}/preview${query}`, {
    method: 'POST',
    body: JSON.stringify(payload),
    signal,
  });
}
export async function submitCommand(
  commandKey: string,
  payload: Record<string, unknown>,
  idempotencyKey: string,
  version?: number,
  signal?: AbortSignal,
  destinationStamp?: string,
) {
  const query = version === undefined ? '' : `?confirm=true&version=${version}`;
  return apiClient<{ data: CommandTaskStatus }>(`/api/commands/${encodeURIComponent(commandKey)}${query}`, {
    method: 'POST',
    headers: {
      'Idempotency-Key': idempotencyKey,
      ...(destinationStamp ? { 'X-Command-Destination': destinationStamp } : {}),
    },
    body: JSON.stringify(payload),
    signal,
  });
}
export async function getCommandTaskStatus(id: number | string, signal?: AbortSignal) {
  return unwrap(await apiClient<{ data: CommandTaskStatus }>(`/api/commands/${id}`, { signal }));
}
export async function listCommandTasks(
  { status, operationId }: { status?: string; operationId?: string },
  signal?: AbortSignal,
): Promise<CommandTaskStatus[]> {
  const query = new URLSearchParams();
  if (status) query.set('status', status);
  if (operationId) query.set('operationId', operationId);
  return unwrap(
    await apiClient<{ data?: CommandTaskStatus[] }>(`/api/commands${query.size ? `?${query}` : ''}`, { signal }),
  );
}
export type CommandTaskAction = 'approve' | 'reject' | 'cancel' | 'reconcile-player-status' | 'reconcile-item-grant';

export async function decideCommand(
  id: number | string,
  action: CommandTaskAction,
  reason?: string,
  signal?: AbortSignal,
) {
  return unwrap(
    await apiClient<{ data: CommandTaskStatus }>(`/api/commands/${id}/${action}`, {
      method: 'POST',
      body: JSON.stringify({ reason }),
      signal,
    }),
  );
}
export async function retryCommand(id: number) {
  return apiClient(`/api/commands/${id}/retry`, { method: 'POST' });
}

export async function listExportJobs(): Promise<ExportJob[]> {
  return unwrap(await apiClient<{ data?: ExportJob[] }>('/api/exports'));
}
export async function requestExport(queryKey: string, query: Record<string, unknown>, format = 'CSV') {
  return apiClient('/api/exports', { method: 'POST', body: JSON.stringify({ queryKey, query, format }) });
}
export async function approveExport(id: number) {
  return apiClient(`/api/exports/${id}/approve`, { method: 'POST' });
}

export async function rejectExport(id: number) {
  return apiClient(`/api/exports/${id}/reject`, { method: 'POST' });
}
export async function downloadExport(id: number): Promise<string> {
  return apiClient(`/api/exports/${id}/content`, { responseType: 'text' });
}
