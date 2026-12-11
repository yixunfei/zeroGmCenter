import { apiClient } from '../apiClient';
import type { ApiError } from '../apiClient';
import type {
  Binding,
  Capability,
  Connection,
  ConnectionCertificate,
  ConnectionCheck,
  ConnectionForm,
  ConnectionReferences,
  Context,
  DataField,
  DataObject,
  Dataset,
  DatasetMetadata,
  EditableDatasetMetadata,
  Grant,
  MetadataDiffView,
  PreviewRequest,
  Probe,
  ProjectDimension,
  ReadRequest,
  ReadResult,
  Resolution,
  Route,
  ScopeOptions,
} from './types';

const base = '/api/data-platform';
async function request<T>(path: string, method = 'GET', value?: unknown, signal?: AbortSignal): Promise<T> {
  const response = await apiClient<{ data: T }>(`${base}${path}`, {
    method,
    signal,
    ...(value === undefined ? {} : { body: JSON.stringify(value) }),
  });
  return response.data;
}
export const listConnections = () => request<Connection[]>('/connections');
export const capabilities = () => request<Capability[]>('/connections/capabilities');
export const saveConnection = (form: ConnectionForm, id?: number) =>
  request<Connection>(`/connections${id ? `/${id}` : ''}`, id ? 'PUT' : 'POST', form);
export const deleteConnection = (item: Connection) =>
  request<void>(`/connections/${item.id}?version=${item.version}`, 'DELETE');
export const connectionReferences = (id: number) => request<ConnectionReferences>(`/connections/${id}/references`);
export const rotateConnectionCredentials = (item: Connection, password: string) =>
  request<Connection>(`/connections/${item.id}/credentials`, 'PUT', { password, version: item.version });
export const testConnection = (id: number) => request<Probe>(`/connections/${id}/test`, 'POST');
export const connectionHistory = (id: number) => request<ConnectionCheck[]>(`/connections/${id}/history`);
export const connectionMetadataDiff = (id: number) => request<MetadataDiffView>(`/connections/${id}/metadata-diff`);
export const connectionCertificate = (id: number) => request<ConnectionCertificate>(`/connections/${id}/certificate`);
export const listObjects = (id: number) => request<DataObject[]>(`/connections/${id}/objects`);
export const objectFields = (id: number, object: string, namespace: string) =>
  request<DataField[]>(`/connections/${id}/fields?${new URLSearchParams({ object, namespace })}`);
export const previewObject = (id: number, body: ReadRequest) =>
  request<ReadResult>(`/connections/${id}/preview`, 'POST', body);
export const listDatasets = (gameId: number) => request<Dataset[]>(`/datasets?gameId=${gameId}`);
export const createDataset = (body: Omit<Dataset, 'id'>) => request<Dataset>('/datasets', 'POST', body);
export const editableDatasetMetadata = (dataset: number) =>
  request<EditableDatasetMetadata>(`/datasets/${dataset}/metadata`);
export const saveDatasetMetadata = (dataset: number, body: EditableDatasetMetadata) =>
  request<EditableDatasetMetadata>(`/datasets/${dataset}/metadata`, 'PUT', body);
export const readableDatasetMetadata = (dataset: number, context: Context) =>
  request<DatasetMetadata>(`/read/${dataset}/metadata`, 'POST', context);
export const listBindings = (dataset: number) => request<Binding[]>(`/datasets/${dataset}/bindings`);
export const deleteDataset = (dataset: Dataset) =>
  request<void>(`/datasets/${dataset.id}?version=${dataset.version}`, 'DELETE');
export const deleteBinding = (binding: Binding) =>
  request<void>(`/bindings/${binding.id}?version=${binding.version}`, 'DELETE');
export const saveBinding = (body: Omit<Binding, 'id'>, id?: number) =>
  request<Binding>(`/bindings${id ? `/${id}` : ''}`, id ? 'PUT' : 'POST', body);
export const listRoutes = (dataset: number) => request<Route[]>(`/datasets/${dataset}/routes`);
export const saveRoute = (body: Omit<Route, 'id'>, id?: number) =>
  request<Route>(`/routes${id ? `/${id}` : ''}`, id ? 'PUT' : 'POST', body);
export const deleteRoute = (route: Route) => request<void>(`/routes/${route.id}?version=${route.version}`, 'DELETE');
export const resolveRoute = (dataset: number, context: Context) =>
  request<Resolution>(`/datasets/${dataset}/resolve`, 'POST', context);
export const listDimensions = (game: number) => request<ProjectDimension[]>(`/dimensions?gameId=${game}`);
export const createDimension = (body: Omit<ProjectDimension, 'id'>) =>
  request<ProjectDimension>('/dimensions', 'POST', body);
export const listGrants = (dataset: number) => request<Grant[]>(`/datasets/${dataset}/grants`);
export const createGrant = (body: Omit<Grant, 'id'>) => request<Grant>('/grants', 'POST', body);
export const revokeGrant = (id: number) => request<void>(`/grants/${id}`, 'DELETE');
export const readableDatasets = (game: number, context: Context) =>
  request<Dataset[]>(`/read/catalog?gameId=${game}`, 'POST', context);
export const previewDataset = (id: number, body: PreviewRequest, refresh = false, signal?: AbortSignal) =>
  request<ReadResult>(`/read/${id}/preview${refresh ? '?refresh=true' : ''}`, 'POST', body, signal);
export const drilldownDataset = (
  id: number,
  definition: PreviewRequest,
  group: Record<string, unknown>,
  signal: AbortSignal,
  drilldownToken?: string,
) => request<ReadResult>(`/read/${id}/drilldown`, 'POST', { definition, group, drilldownToken }, signal);

/**
 * OpenAPI 导入 parse/preview/submit（D06 切片 C）。parse 只为人工选择候选 operation；
 * preview 为候选映射/分页建议的人工确认面；submit 只发送人工确认后的登记表单，服务端
 * 每次重新解析文档，不采信前端候选。失败只保留固定错误码与 traceId，不回显文档或凭据。
 */
export type OpenApiOperationCandidate = {
  operationKey: string;
  operationId: string | null;
  method: string;
  selectable: boolean;
  blockReasons: { code: string; nodePath: string }[] | null;
};

export type OpenApiParseResult = {
  status: string;
  documentSha256: string;
  documentBytes: number;
  operations: OpenApiOperationCandidate[] | null;
  errors: { code: string }[] | null;
};

export async function parseOpenApiDocument(document: Blob): Promise<OpenApiParseResult> {
  const body = new FormData();
  body.append('document', document, 'openapi.json');
  const response = await apiClient<{ data: OpenApiParseResult }>('/api/data-platform/openapi/parse', {
    method: 'POST',
    body,
  });
  return response.data;
}

export type OpenApiMappingCandidate = {
  physical: string;
  logical: string;
  valueType: string;
  nullable: boolean;
  enumValues: string[] | null;
  enumValueCount: number | null;
};

export type OpenApiPreviewResult = {
  status: string;
  documentSha256: string;
  operation: { operationMethod: string; operationDigest: string; operationIdPresent: boolean };
  mappingCandidates: OpenApiMappingCandidate[];
  paginationHints: unknown;
  missing: { kind: string; detail: string }[] | null;
};

export type OpenApiPreviewSelections = {
  mappings: { physical: string; logical: string }[];
  paginationSlot: string | null;
};

export async function previewOpenApiImport(input: {
  document: Blob;
  dataSourceId: number;
  dataSourceConfigVersion: number;
  operationKey: string;
  operationId?: string;
  pathParamValues?: Record<string, string>;
  selections?: OpenApiPreviewSelections;
}): Promise<OpenApiPreviewResult> {
  const body = new FormData();
  body.append('document', input.document, 'openapi.json');
  body.append('dataSourceId', String(input.dataSourceId));
  body.append('dataSourceConfigVersion', String(input.dataSourceConfigVersion));
  body.append('operationKey', input.operationKey);
  if (input.operationId) body.append('operationId', input.operationId);
  if (input.pathParamValues) body.append('pathParamValues', JSON.stringify(input.pathParamValues));
  if (input.selections) body.append('selections', JSON.stringify(input.selections));
  const response = await apiClient<{ data: OpenApiPreviewResult }>('/api/data-platform/openapi/preview', {
    method: 'POST',
    body,
  });
  return response.data;
}

export type OpenApiSubmitInput = {
  document: Blob;
  dataSourceId: number;
  dataSourceConfigVersion: number;
  operationKey: string;
  operationId?: string;
  pathParamValues?: Record<string, string>;
  datasetMode: 'EXISTING' | 'CREATE_NEW';
  datasetId?: number;
  bindingId?: number;
  bindingVersion?: number;
  dataset?: unknown;
  binding: unknown;
};

export async function submitOpenApiImport(input: OpenApiSubmitInput): Promise<Binding> {
  const body = new FormData();
  body.append('document', input.document, 'openapi.json');
  body.append('dataSourceId', String(input.dataSourceId));
  body.append('dataSourceConfigVersion', String(input.dataSourceConfigVersion));
  body.append('operationKey', input.operationKey);
  if (input.operationId) body.append('operationId', input.operationId);
  if (input.pathParamValues) body.append('pathParamValues', JSON.stringify(input.pathParamValues));
  body.append('datasetMode', input.datasetMode);
  if (input.datasetId != null) body.append('datasetId', String(input.datasetId));
  if (input.bindingId != null) body.append('bindingId', String(input.bindingId));
  if (input.bindingVersion != null) body.append('bindingVersion', String(input.bindingVersion));
  if (input.dataset !== undefined) body.append('dataset', JSON.stringify(input.dataset));
  body.append('binding', JSON.stringify(input.binding));
  try {
    const response = await apiClient<{ data: Binding }>('/api/data-platform/openapi/submit', {
      method: 'POST',
      body,
    });
    return response.data;
  } catch (error) {
    const failure = error as ApiError;
    const code = failure.code ?? 'VALIDATION_ERROR';
    const trace = failure.traceId ? ` traceId=${failure.traceId}` : '';
    throw new Error(`${code}${trace}`);
  }
}
export const scopeOptions = (game: number) => request<ScopeOptions>(`/read/options?gameId=${game}`);
