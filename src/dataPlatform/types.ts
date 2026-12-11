export type ConnectorType = 'MYSQL' | 'MONGODB' | 'CLICKHOUSE' | 'ELASTICSEARCH' | 'TIMESCALEDB' | 'HTTP_JSON';
export type ValueType =
  | 'STRING'
  | 'INTEGER'
  | 'DECIMAL'
  | 'BOOLEAN'
  | 'DATE'
  | 'DATETIME'
  | 'OBJECT'
  | 'ARRAY'
  | 'UNKNOWN';
export type DataField = {
  name: string;
  type: ValueType;
  nullable: boolean;
  filterOnly?: boolean;
  nestedPaths?: string[];
};
export type DataObject = { namespace: string; name: string; kind: string };
export type ConnectionSettings = {
  databaseType: ConnectorType;
  host: string;
  port: number;
  databaseName: string;
  username: string;
  authDatabase: string;
  tls: boolean;
  allowPublicKeyRetrieval: boolean;
  remoteConnectionId: number | null;
  timeoutSeconds: number;
};
export type ConnectionForm = {
  name: string;
  description: string;
  settings: ConnectionSettings;
  password: string;
  enabled: boolean;
  version: number;
};
export type Connection = Omit<ConnectionForm, 'password'> & {
  id: number;
  /** 数据源配置版本，与服务端 configVersion 对应。 */
  configVersion?: number;
  passwordConfigured: boolean;
  lastTestedAt: string | null;
  lastTestSuccess: boolean | null;
  lastTestError: string | null;
};
/** Real reference counts of a managed connection; any non-zero value blocks deletion server-side. */
export type ConnectionReferences = {
  datasets: number;
  bindings: number;
  routes: number;
  zones: number;
  environments: number;
};
export type Capability = {
  databaseType: ConnectorType;
  label: string;
  installed: boolean;
  discovery: boolean;
  filtering: boolean;
  sorting: boolean;
  preview: boolean;
  description: string;
};
export type Probe = {
  verification: 'ENDPOINT' | 'CONFIGURATION_ONLY';
  success: boolean;
  message: string;
  serverVersion: string;
  extensionReady: boolean;
  latencyMs: number;
};
export type ConnectionCheck = {
  verification: 'ENDPOINT' | 'CONFIGURATION_ONLY';
  id: number;
  success: boolean;
  message: string;
  latencyMs: number;
  checkedAt: string;
  configVersion: number;
};
/** On-demand comparison between dataset bindings and the live source fields of a connection. */
export type MetadataDiffView = {
  bindings: {
    bindingId: number;
    bindingName: string;
    datasetName: string;
    namespace: string;
    object: string;
    status: 'OK' | 'DRIFTED' | 'SOURCE_UNAVAILABLE';
    message: string | null;
    differences: {
      kind: string;
      logical: string | null;
      physical: string | null;
      expectedType: string | null;
      actualType: string | null;
    }[];
  }[];
};
/** On-demand TLS certificate expiry information for a connection. */
export type ConnectionCertificate = {
  supported: boolean;
  status: 'VALID' | 'EXPIRING_SOON' | 'EXPIRED' | 'NOT_APPLICABLE' | 'UNSUPPORTED' | 'ERROR';
  subject: string | null;
  issuer: string | null;
  notBefore: string | null;
  notAfter: string | null;
  daysRemaining: number | null;
  message: string | null;
};
export type Filter = {
  field: string;
  operator: 'EQ' | 'NE' | 'GT' | 'GTE' | 'LT' | 'LTE' | 'IN' | 'IS_NULL' | 'NOT_NULL' | 'IN_RELATIVE_TIME';
  value: unknown;
  relativeTime?: RelativeTime;
};
export type RelativeTime = {
  mode: 'ROLLING' | 'PREVIOUS_CALENDAR' | 'CURRENT_CALENDAR';
  unit: TimeBucketUnit;
  amount: number;
  timeZone: string;
};
export type Sort = { field: string; descending: boolean };
export type ReadRequest = {
  namespace: string;
  object: string;
  fields: string[];
  filters: Filter[];
  sort: Sort[];
  limit: number;
};
export type ReadResult = {
  fields: DataField[];
  rows: Record<string, unknown>[];
  truncated: boolean;
  completeness: string;
  elapsedMs: number;
  receipt?: {
    fetchedAt: string;
    origin: 'SOURCE' | 'CACHE' | 'SHARED';
    approximateMetrics: boolean;
    drilldown: boolean;
    drilldownToken?: string;
  };
};
export type Dataset = { id: number; gameId: number; key: string; name: string; fields: DataField[]; version: number };
export type DatasetFieldNote = { label?: string | null; description?: string | null };
export type DatasetDocumentation = {
  description?: string | null;
  fields: Record<string, DatasetFieldNote>;
};
export type EditableDatasetMetadata = { version: number; documentation: DatasetDocumentation };
export type DatasetFieldMetadata = Omit<DataField, 'filterOnly' | 'nestedPaths'> &
  DatasetFieldNote & {
    nativeType?: string | null;
    selectable: boolean;
    masked: boolean;
    filterable: boolean;
    sortable: boolean;
    groupable: boolean;
    exportable: boolean;
  };
export type DatasetMetadata = {
  description?: string | null;
  sourceType?: ConnectorType | null;
  aggregate: boolean;
  exactDistinct: boolean;
  fields: DatasetFieldMetadata[];
};
export type ScopeValue = 'GAME_KEY' | 'ENVIRONMENT_KEY' | 'REGION_KEY' | 'CHANNEL_KEY' | 'ZONE_NAME' | 'ZONE_ID';
/**
 * Registered page/pageSize pagination contract for one HTTP endpoint binding; null means the
 * binding stays in single-response preview mode. Mirrors DataContract.HttpPagination.
 */
export type HttpPagination = {
  itemsField: string;
  hasNextField: string;
  pageEchoField: string | null;
  pageParam: string;
  pageSizeParam: string;
  pageSize: number;
  maxRequests: number;
  maxRows: number;
  maxBytes: number;
  maxDurationMs: number;
};
/**
 * Registered offset/limit pagination contract for one HTTP endpoint binding; mutually exclusive
 * with HttpPagination at the registration layer. Slice A ships the type for accurate display and
 * coexistence protection only — the editing form arrives in a later slice.
 * Mirrors DataContract.HttpOffsetPagination.
 */
export type HttpOffsetPagination = {
  itemsField: string;
  hasNextField: string;
  offsetEchoField: string | null;
  offsetParam: string;
  limitParam: string;
  limit: number;
  maxRequests: number;
  maxRows: number;
  maxBytes: number;
  maxDurationMs: number;
};
/**
 * Registered cursor pagination contract for one HTTP endpoint binding; mutually exclusive with
 * HttpPagination and HttpOffsetPagination at the registration layer. The server-returned opaque
 * cursor token travels via the registered cursor parameter; the optional page-size parameter is
 * sent when one is registered. Mirrors DataContract.HttpCursorPagination.
 */
export type HttpCursorPagination = {
  itemsField: string;
  hasNextField: string;
  nextCursorField: string;
  cursorParam: string;
  pageSizeParam: string | null;
  pageSize: number;
  maxRequests: number;
  maxRows: number;
  maxBytes: number;
  maxDurationMs: number;
};
export type Binding = {
  id: number;
  datasetId: number;
  dataSourceId: number;
  name: string;
  namespace: string;
  object: string;
  mapping: { logical: string; physical: string }[];
  fixedFilters: Filter[];
  scopeColumns: { value: ScopeValue; field: string }[];
  distribution: 'DEDICATED_OBJECT' | 'SHARED_OBJECT';
  enabled: boolean;
  version: number;
  httpPagination: HttpPagination | null;
  httpOffsetPagination: HttpOffsetPagination | null;
  httpCursorPagination: HttpCursorPagination | null;
};
export type Dimension = 'ENVIRONMENT' | 'REGION' | 'CHANNEL' | 'ZONE';
export type Selector = { mode: 'ANY' | 'EXACT' | 'UNSCOPED'; value: string | null };
export type ScopePolicy = { selectors: Record<Dimension, Selector> };
export type Route = {
  id: number;
  datasetId: number;
  bindingId: number;
  name: string;
  scope: ScopePolicy;
  priority: number;
  enabled: boolean;
  version: number;
};
export type Context = {
  environmentId: number | null;
  regionKey: string | null;
  channelKey: string | null;
  zoneId: number | null;
};
export type AggregateOperation = 'COUNT_ROWS' | 'COUNT_NON_NULL' | 'COUNT_DISTINCT' | 'SUM' | 'AVG' | 'MIN' | 'MAX';
export type TimeBucketUnit = 'MINUTE' | 'HOUR' | 'DAY' | 'WEEK' | 'MONTH';
export type TimeBucket = { unit: TimeBucketUnit; timeZone: string };
export type TimeBucketSupport = 'UTC_ONLY' | 'CALENDAR_ZONES' | 'UNSUPPORTED';
export type Aggregation = {
  groups: string[];
  metrics: { operation: AggregateOperation; field: string | null }[];
  timeBuckets?: Record<string, TimeBucket>;
};
export type FilterGroup<T> = {
  logic: 'AND' | 'OR' | 'NESTED_AND' | 'NESTED_OR';
  filters?: T[];
  groups?: FilterGroup<T>[];
  nestedScopeField?: string;
};
export type ConditionGroup = FilterGroup<Filter>;

export type PreviewRequest = {
  context: Context;
  fields: string[];
  filters: Filter[];
  filterGroup?: ConditionGroup | null;
  sort: Sort[];
  limit: number;
  aggregation?: Aggregation | null;
};
export type QueryPage = {
  cursor: string;
  sequence: number;
  returnedRows: number;
  expiresAt: string;
  batch: { fields: DataField[]; rows: Record<string, unknown>[]; hasMore: boolean; consistency: string };
};
export type ProjectDimension = { id: number; gameId: number; kind: 'REGION' | 'CHANNEL'; key: string; name: string };
export type Grant = {
  id: number;
  datasetId: number;
  subjectType: 'USER' | 'ROLE' | 'TEAM';
  subject: string;
  scope: ScopePolicy;
};
export type Resolution = {
  status: string;
  route: Route | null;
  binding: Binding | null;
  candidates: { routeId: number; name: string; matched: boolean; enabled: boolean; priority: number; reason: string }[];
  enforcedFilters: Filter[];
  versions: Record<string, number>;
};
export type ScopeOption = { value: string; label: string };
export type ScopeOptions = Record<Dimension, ScopeOption[]>;
export const CONNECTORS: Record<ConnectorType, { label: string; port: number; detail: string }> = {
  MYSQL: { label: 'MySQL', port: 3306, detail: '玩家、账户与业务记录' },
  MONGODB: { label: 'MongoDB', port: 27017, detail: '文档、角色与游戏日志' },
  CLICKHOUSE: { label: 'ClickHouse', port: 8123, detail: '订单、事件与分析数据' },
  ELASTICSEARCH: { label: 'Elasticsearch', port: 9200, detail: '索引与日志搜索' },
  TIMESCALEDB: { label: 'TimescaleDB', port: 5432, detail: '时序指标与状态历史' },
  HTTP_JSON: { label: 'HTTP API', port: 443, detail: '在线玩家与实时游戏接口' },
};
export const DIMENSION_LABELS: Record<Dimension, string> = {
  ENVIRONMENT: '环境',
  REGION: '地区',
  CHANNEL: '渠道',
  ZONE: '区服',
};
export const SCOPE_VALUE_LABELS: Record<ScopeValue, string> = {
  GAME_KEY: '游戏标识',
  ENVIRONMENT_KEY: '环境标识',
  REGION_KEY: '地区标识',
  CHANNEL_KEY: '渠道标识',
  ZONE_NAME: '区服名称',
  ZONE_ID: '区服 ID',
};
export const emptyScope = (): ScopePolicy => ({
  selectors: {
    ENVIRONMENT: { mode: 'ANY', value: null },
    REGION: { mode: 'ANY', value: null },
    CHANNEL: { mode: 'ANY', value: null },
    ZONE: { mode: 'ANY', value: null },
  },
});
export const emptyContext = (): Context => ({ environmentId: null, regionKey: null, channelKey: null, zoneId: null });
