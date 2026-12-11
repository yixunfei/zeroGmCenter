import { useCallback, useRef, useState } from 'react';
import { useScope } from '../../scope';
import { useNotice } from '../../notifications';
import {
  createDataset,
  listDatasets,
  parseOpenApiDocument,
  previewOpenApiImport,
  saveBinding,
  submitOpenApiImport,
} from '../api';
import {
  applyMappingCandidates,
  clearOpenApiImportDraft,
  emptyOpenApiImportDraft,
  openApiSubmitInput,
  previewAcceptable,
  previewIdentity,
  samePreviewIdentity,
  templateParamNames,
  templateParamsComplete,
  type OpenApiImportDraft,
  type OpenApiPreviewIdentity,
} from './openapiImportDraft';
import type { OpenApiMappingCandidate } from '../api';
import {
  SCOPE_VALUE_LABELS,
  type Binding,
  type Connection,
  type DataField,
  type DataObject,
  type Dataset,
  type ScopeValue,
} from '../types';
import { useRemote } from '../useRemote';
import { FilterEditor } from '../components/FilterEditor';
import type { Filter } from '../types';
import { EmptyState, InputField, StatusMessage } from '../components/Primitives';
import { PaginationRegistrationEditor, type PaginationMode } from './PaginationRegistrationEditor';
import {
  defaultCursorPaginationForm,
  defaultOffsetPaginationForm,
  defaultPaginationForm,
  paginationSlotsFor,
  type HttpCursorPaginationForm,
  type HttpOffsetPaginationForm,
  type HttpPaginationForm,
  type PaginationSlots,
} from './paginationRegistration';

export function DatasetFromObject(props: {
  source: Connection;
  object: DataObject;
  fields: DataField[];
  allFields: DataField[];
}) {
  const { gameId } = useScope();
  if (!gameId)
    return (
      <EmptyState title="先选择所属游戏">请在顶部项目选择器中选择游戏，然后建立数据集。不需要创建区服。</EmptyState>
    );
  return <MappingForm key={`${gameId}:${props.object.name}`} gameId={gameId} {...props} />;
}

function MappingForm({
  gameId,
  source,
  object,
  fields,
  allFields,
}: {
  gameId: number;
  source: Connection;
  object: DataObject;
  fields: DataField[];
  allFields: DataField[];
}) {
  const draft = useMappingDraft({ gameId, source, object, fields, allFields });
  const { remote, created, busy, error, saved, existing, submit } = draft;
  if (saved)
    return (
      <div className="dp-success" role="status">
        数据映射已保存。切换到“数据集与路由”，为它选择适用范围并启用路由。
      </div>
    );
  return (
    <form
      className="dp-mapping"
      onSubmit={(event) => {
        event.preventDefault();
        void submit();
      }}
    >
      <h3>建立业务数据映射</h3>
      <p className="dp-help">同一个数据集可以在不同地区、渠道或区服使用不同的数据库与字段结构。</p>
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      <DatasetChoice draft={draft} />
      {source.settings.databaseType === 'HTTP_JSON' && <OpenApiImportWizard draft={draft} source={source} />}
      {existing && (
        <FieldMappingEditor
          fields={draft.logical}
          available={allFields}
          value={draft.mapping}
          onChange={draft.changeMapping}
        />
      )}
      <MappingOptionsSection draft={draft} source={source} allFields={allFields} />
    </form>
  );
}

/** 映射选项区（STRUCTURE-01：自 MappingForm 提取）：存储方式、范围列、固定条件/分页与提交按钮。 */
function MappingOptionsSection({
  draft,
  source,
  allFields,
}: {
  draft: ReturnType<typeof useMappingDraft>;
  source: Connection;
  allFields: DataField[];
}) {
  const { distribution, setDistribution, busy, error, created } = draft;
  return (
    <>
      <InputField label="数据存储方式">
        <select
          value={distribution}
          onChange={(event) => setDistribution(event.target.value as Binding['distribution'])}
        >
          <option value="DEDICATED_OBJECT">此对象为当前游戏独占</option>
          <option value="SHARED_OBJECT">多个游戏共享同一数据对象</option>
        </select>
      </InputField>
      <ScopeColumnsEditor
        fields={allFields}
        value={draft.scopeColumns}
        onChange={draft.setScopeColumns}
        requireGame={distribution === 'SHARED_OBJECT'}
      />
      {source.settings.databaseType !== 'HTTP_JSON' && (
        <FilterEditor
          fields={allFields.filter((field) => !field.filterOnly)}
          value={draft.fixedFilters}
          onChange={draft.setFixedFilters}
          label="固定数据条件"
        />
      )}
      {source.settings.databaseType === 'HTTP_JSON' && (
        <PaginationRegistrationEditor
          mode={draft.paginationMode}
          onModeChange={draft.setPaginationMode}
          form={draft.paginationForm}
          offsetForm={draft.offsetPaginationForm}
          cursorForm={draft.cursorPaginationForm}
          onFormChange={draft.setPaginationForm}
          onOffsetFormChange={draft.setOffsetPaginationForm}
          onCursorFormChange={draft.setCursorPaginationForm}
          disabled={busy}
        />
      )}
      <StatusMessage error={error} />
      <button className="primary" disabled={busy || !draft.logical.length} type="submit">
        {busy ? '正在校验与保存…' : created ? '继续保存绑定' : '保存数据映射'}
      </button>
    </>
  );
}

function FieldMappingEditor({
  fields,
  available,
  value,
  onChange,
}: {
  fields: DataField[];
  available: DataField[];
  value: Record<string, string>;
  onChange: (value: Record<string, string>) => void;
}) {
  return (
    <div className="dp-form-grid">
      {fields.map((field) => (
        <InputField key={field.name} label={`${field.name} 的来源字段`}>
          <select
            required
            value={value[field.name] || (available.some((item) => item.name === field.name) ? field.name : '')}
            onChange={(event) => {
              if (event.target.value !== (value[field.name] ?? '')) {
                onChange({ ...value, [field.name]: event.target.value });
              }
            }}
          >
            <option value="">请选择</option>
            {available
              .filter((item) => item.type === field.type && !!item.filterOnly === !!field.filterOnly)
              .map((item) => (
                <option key={item.name}>{item.name}</option>
              ))}
          </select>
        </InputField>
      ))}
    </div>
  );
}

function ScopeColumnsEditor({
  fields,
  value,
  onChange,
  requireGame,
}: {
  fields: DataField[];
  value: Binding['scopeColumns'];
  onChange: (value: Binding['scopeColumns']) => void;
  requireGame: boolean;
}) {
  return (
    <fieldset className="dp-filter-editor">
      <legend>强制数据范围</legend>
      <p className="dp-help">仅配置实际存在的范围字段。查询时自动添加，运营人员不能移除。</p>
      <div className="dp-form-grid">
        {(Object.entries(SCOPE_VALUE_LABELS) as [ScopeValue, string][]).map(([dimension, label]) => (
          <InputField key={dimension} label={label}>
            <select
              required={requireGame && dimension === 'GAME_KEY'}
              value={value.find((item) => item.value === dimension)?.field || ''}
              onChange={(event) =>
                onChange([
                  ...value.filter((item) => item.value !== dimension),
                  ...(event.target.value ? [{ value: dimension, field: event.target.value }] : []),
                ])
              }
            >
              <option value="">不按此维度筛选</option>
              {fields
                .filter((field) => !field.filterOnly && !['OBJECT', 'ARRAY', 'UNKNOWN'].includes(field.type))
                .map((field) => (
                  <option key={field.name}>{field.name}</option>
                ))}
            </select>
          </InputField>
        ))}
      </div>
    </fieldset>
  );
}

type MappingProps = {
  gameId: number;
  source: Connection;
  object: DataObject;
  fields: DataField[];
  allFields: DataField[];
};

/**
 * Registration slots of the create form: only an HTTP source can register a protocol, so every
 * other source maps to the all-null slots whatever its (unrendered) mode state holds; an HTTP
 * source converts exactly the selected mode's form, both other slots explicitly null.
 */
function createFormSlots(
  source: Connection,
  mode: PaginationMode,
  pageForm: HttpPaginationForm,
  offsetForm: HttpOffsetPaginationForm,
  cursorForm: HttpCursorPaginationForm,
): PaginationSlots | 'invalid' {
  if (source.settings.databaseType !== 'HTTP_JSON')
    return { httpPagination: null, httpOffsetPagination: null, httpCursorPagination: null };
  return paginationSlotsFor(mode, pageForm, offsetForm, cursorForm);
}

/**
 * The create-form binding payload: every identity/mapping field of the draft and the three
 * protocol slots verbatim — the create form registers exactly one protocol at most.
 */
function createBindingPayload(
  source: Connection,
  object: DataObject,
  datasetId: number,
  logical: DataField[],
  mapping: Record<string, string>,
  fixedFilters: Filter[],
  scopeColumns: Binding['scopeColumns'],
  distribution: Binding['distribution'],
  slots: PaginationSlots,
) {
  return {
    datasetId,
    dataSourceId: source.id,
    name: `${source.name} / ${object.name}`,
    namespace: object.namespace,
    object: object.name,
    mapping: logical.map((field) => ({ logical: field.name, physical: mapping[field.name] || field.name })),
    fixedFilters,
    scopeColumns,
    distribution,
    enabled: true,
    version: 0,
    httpPagination: slots.httpPagination,
    httpOffsetPagination: slots.httpOffsetPagination,
    httpCursorPagination: slots.httpCursorPagination,
  };
}

function useMappingDraft({ gameId, source, object, fields }: MappingProps) {
  const remote = useRemote(useCallback(() => listDatasets(gameId), [gameId]));
  const [datasetId, setDatasetId] = useState<number | null>(null);
  const [created, setCreated] = useState<Dataset | null>(null);
  const [name, setName] = useState('');
  const [key, setKey] = useState('');
  const [distribution, setDistribution] = useState<Binding['distribution']>('DEDICATED_OBJECT');
  const [mapping, setMapping] = useState<Record<string, string>>({});
  const [scopeColumns, setScopeColumns] = useState<Binding['scopeColumns']>([]);
  const [fixedFilters, setFixedFilters] = useState<Filter[]>([]);
  const [paginationMode, setPaginationMode] = useState<PaginationMode>('preview');
  const [paginationForm, setPaginationForm] = useState<HttpPaginationForm>(defaultPaginationForm);
  const [offsetPaginationForm, setOffsetPaginationForm] =
    useState<HttpOffsetPaginationForm>(defaultOffsetPaginationForm);
  const [cursorPaginationForm, setCursorPaginationForm] =
    useState<HttpCursorPaginationForm>(defaultCursorPaginationForm);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [saved, setSaved] = useState(false);
  const [openApiDraft, setOpenApiDraft] = useState<OpenApiImportDraft>(emptyOpenApiImportDraft);
  const [previewConfirmation, setPreviewConfirmation] = useState<OpenApiPreviewIdentity | null>(null);
  const notice = useNotice();
  const existing = created || remote.value?.find((item) => item.id === datasetId);
  const logical = existing?.fields || fields;
  const submit = useMappingSubmit({
    gameId,
    source,
    object,
    fields,
    logical,
    mapping,
    fixedFilters,
    scopeColumns,
    distribution,
    pagination: { paginationMode, paginationForm, offsetPaginationForm, cursorPaginationForm },
    identity: { name, key, existing: existing ?? null },
    openApi: { openApiDraft, setOpenApiDraft, previewConfirmation },
    status: { busy, setBusy, setError, setSaved, setCreated },
    callbacks: { notice, remote },
  });
  return {
    fixedFilters,
    setFixedFilters,
    remote,
    datasetId,
    setDatasetId,
    created,
    name,
    setName,
    key,
    setKey,
    distribution,
    setDistribution,
    mapping,
    setMapping,
    previewConfirmation,
    setPreviewConfirmation,
    changeMapping: (next: Record<string, string>) => {
      setMapping(next);
      setPreviewConfirmation(null);
    },
    scopeColumns,
    setScopeColumns,
    paginationMode,
    setPaginationMode,
    paginationForm,
    setPaginationForm,
    offsetPaginationForm,
    setOffsetPaginationForm,
    cursorPaginationForm,
    setCursorPaginationForm,
    busy,
    error,
    saved,
    existing,
    logical,
    submit,
    openApiDraft,
    setOpenApiDraft,
  };
}

/** useMappingSubmit 的参数（STRUCTURE-01：类型别名供拆分出的提交函数复用）。 */
type MappingSubmitArgs = {
  gameId: number;
  source: Connection;
  object: DataObject;
  fields: DataField[];
  logical: DataField[];
  mapping: Record<string, string>;
  fixedFilters: Filter[];
  scopeColumns: Binding['scopeColumns'];
  distribution: Binding['distribution'];
  pagination: {
    paginationMode: PaginationMode;
    paginationForm: HttpPaginationForm;
    offsetPaginationForm: HttpOffsetPaginationForm;
    cursorPaginationForm: HttpCursorPaginationForm;
  };
  identity: { name: string; key: string; existing: Dataset | null };
  openApi: {
    openApiDraft: OpenApiImportDraft;
    setOpenApiDraft: (next: OpenApiImportDraft) => void;
    previewConfirmation: OpenApiPreviewIdentity | null;
  };
  status: {
    busy: boolean;
    setBusy: (v: boolean) => void;
    setError: (v: string) => void;
    setSaved: (v: boolean) => void;
    setCreated: (dataset: Dataset) => void;
  };
  callbacks: { notice: { success: (m: string) => void }; remote: { refresh: () => void } };
};

const PREVIEW_GATE = '请先完成 OpenAPI 预览并人工确认映射后再保存';

/** 当前草稿是否仍对应最近一次成功 preview 且映射已人工确认、无候选缺口。 */
function importPreviewConfirmed(
  args: MappingSubmitArgs,
  logical: DataField[],
  mapping: Record<string, string>,
): boolean {
  const draft = args.openApi.openApiDraft;
  const confirmed = args.openApi.previewConfirmation;
  const current = previewIdentity({
    document: draft.document,
    operationKey: draft.operationKey,
    pathParamValues: draft.pathParamValues,
    configVersion: draft.dataSourceConfigVersion,
    candidates: draft.candidates.map((item) => ({
      physical: item.sourceField,
      valueType: item.suggestedType,
      nullable: item.nullable,
    })),
  });
  if (!samePreviewIdentity(confirmed, current) || draft.candidates.length === 0 || draft.previewMissing) return false;
  return logical.every((field) => {
    const physical = mapping[field.name];
    return (
      !!physical && draft.candidates.some((item) => item.sourceField === physical && item.suggestedType === field.type)
    );
  });
}

/** 保存成功收尾：成功状态、通知与列表刷新，两条提交链路共用。 */
function markSaved(args: MappingSubmitArgs) {
  args.status.setSaved(true);
  args.callbacks.notice.success('数据映射已保存，请在“数据集与路由”中配置适用范围并启用。');
  args.callbacks.remote.refresh();
}

/**
 * 导入链路（WIZARD-01）：上传过 OpenAPI 文档的 HTTP 源走 submitOpenApiImport。返回 true
 * 表示本次提交已终结（成功或被拦截/失败）；false 表示未启用导入模式，继续普通链路。
 * 失败保持导入模式与已上传文档，要求重新上传/重解析后重试，不回退普通 createDataset/saveBinding。
 */
async function runImportSubmit(args: MappingSubmitArgs, slots: PaginationSlots): Promise<boolean> {
  const { source, object, fields, logical, mapping, fixedFilters, scopeColumns, distribution } = args;
  const { identity, openApi, status } = args;
  if (source.settings.databaseType !== 'HTTP_JSON' || !openApi.openApiDraft.document) return false;
  const payload = createBindingPayload(
    source,
    object,
    identity.existing?.id ?? 0,
    logical,
    mapping,
    fixedFilters,
    scopeColumns,
    distribution,
    slots,
  );
  const submitted = openApiSubmitInput({
    draft: openApi.openApiDraft,
    sourceId: source.id,
    gameId: args.gameId,
    datasetId: identity.existing?.id ?? null,
    datasetName: identity.name,
    datasetKey: identity.key,
    fields,
    binding: payload,
  });
  if (submitted === 'incomplete' || !importPreviewConfirmed(args, logical, mapping)) {
    // 保持导入模式：只提示补全，不清空已上传文档与已选操作。
    status.setError(
      submitted === 'incomplete' ? '请先完成 OpenAPI 文档上传、候选操作选择、模板参数与映射确认' : PREVIEW_GATE,
    );
    return true;
  }
  try {
    await submitOpenApiImport(submitted);
  } catch (error) {
    // 导入失败：保持导入模式与草稿，不回退普通链路（WIZARD-01）。
    status.setError(error instanceof Error ? error.message : '保存失败');
    return true;
  }
  markSaved(args);
  openApi.setOpenApiDraft(clearOpenApiImportDraft());
  return true;
}

/** 普通链路：createDataset + saveBinding。部分创建后记住已建数据集，重试只补绑定。 */
async function runRegularSubmit(args: MappingSubmitArgs, slots: PaginationSlots) {
  const { source, object, fields, logical, mapping, fixedFilters, scopeColumns, distribution } = args;
  const { identity, status } = args;
  const dataset =
    identity.existing ||
    (await createDataset({ gameId: args.gameId, name: identity.name, key: identity.key, fields, version: 0 }));
  // 部分创建（数据集已建、绑定保存失败）时记住已建数据集，重试只补绑定，不重复建集。
  if (!identity.existing) status.setCreated(dataset);
  await saveBinding(
    createBindingPayload(source, object, dataset.id, logical, mapping, fixedFilters, scopeColumns, distribution, slots),
  );
  markSaved(args);
}

/**
 * 提交动作（STRUCTURE-01：自 useMappingDraft 提取，编排门禁与两条提交链路）。
 */
function useMappingSubmit(args: MappingSubmitArgs) {
  const { source, pagination, status } = args;
  return async () => {
    const slots = createFormSlots(
      source,
      pagination.paginationMode,
      pagination.paginationForm,
      pagination.offsetPaginationForm,
      pagination.cursorPaginationForm,
    );
    if (slots === 'invalid') {
      status.setError('分页登记存在未填或越界的字段，请修正后再保存');
      return;
    }
    if (status.busy) return;
    status.setBusy(true);
    status.setError('');
    try {
      if (!(await runImportSubmit(args, slots))) {
        await runRegularSubmit(args, slots);
      }
    } catch (error) {
      status.setError(error instanceof Error ? error.message : '保存失败');
    } finally {
      status.setBusy(false);
    }
  };
}

/**
 * 最小导入向导（WIZARD-01）：上传并 parse → 人工选择候选 operation → 模板 path 参数 →
 * preview 人工确认候选映射 → 下方既有映射表单确认 → submit。不持久化草稿；保存时服务端
 * 重新解析并重算路径（PATH-01），前端候选仅用于人工选择。
 */
function invalidatePreview(draft: ReturnType<typeof useMappingDraft>) {
  draft.setPreviewConfirmation(null);
}

type PreviewSurface = {
  operations: { operationKey: string; operationId: string | null }[];
  parseError: string;
  parsing: boolean;
  previewError: string;
  previewing: boolean;
  previewCandidates: OpenApiMappingCandidate[] | null;
  previewSnapshot: OpenApiPreviewIdentity | null;
};

function useOpenApiPreviewSurface(): PreviewSurface & {
  setOperations: (value: PreviewSurface['operations']) => void;
  setParseError: (value: string) => void;
  setParsing: (value: boolean) => void;
  setPreviewError: (value: string) => void;
  setPreviewing: (value: boolean) => void;
  setPreviewCandidates: (value: OpenApiMappingCandidate[] | null) => void;
  setPreviewSnapshot: (value: OpenApiPreviewIdentity | null) => void;
  clearPreview: () => void;
} {
  const [operations, setOperations] = useState<PreviewSurface['operations']>([]);
  const [parseError, setParseError] = useState('');
  const [parsing, setParsing] = useState(false);
  const [previewError, setPreviewError] = useState('');
  const [previewing, setPreviewing] = useState(false);
  const [previewCandidates, setPreviewCandidates] = useState<OpenApiMappingCandidate[] | null>(null);
  const [previewSnapshot, setPreviewSnapshot] = useState<OpenApiPreviewIdentity | null>(null);
  const clearPreview = () => {
    // 忙态归属（WIZARD-01/R5）：清空预览面即宣告输入失效，在途请求同步失去忙态归属，
    // 立即释放 previewing 让当前合法输入可再次预览；过期请求的成功/失败/finally 不得改回。
    setPreviewCandidates(null);
    setPreviewSnapshot(null);
    setPreviewError('');
    setPreviewing(false);
  };
  return {
    operations,
    setOperations,
    parseError,
    setParseError,
    parsing,
    setParsing,
    previewError,
    setPreviewError,
    previewing,
    setPreviewing,
    previewCandidates,
    setPreviewCandidates,
    previewSnapshot,
    setPreviewSnapshot,
    clearPreview,
  };
}

function OpenApiImportWizard({ draft, source }: { draft: ReturnType<typeof useMappingDraft>; source: Connection }) {
  const { openApiDraft, setOpenApiDraft, busy } = draft;
  const surface = useOpenApiPreviewSurface();
  const { operations, parseError, parsing, previewError, previewing, previewCandidates, previewSnapshot } = surface;
  // 单调请求代次（WIZARD-01）：输入变化或新 preview 都使在途响应过期；
  // 只有仍属于当前输入的最新请求可以写 mapping/候选/确认/错误/预览中状态。
  const previewGeneration = useRef(0);
  const patch = (next: Partial<OpenApiImportDraft>) => {
    previewGeneration.current += 1;
    invalidatePreview(draft);
    surface.clearPreview();
    setOpenApiDraft({ ...openApiDraft, ...next, candidates: next.candidates ?? [], previewMissing: false });
  };

  const handleDocument = (file: Blob | null) =>
    loadOpenApiDocument(file, surface, () =>
      patch({
        document: file,
        operationKey: '',
        operationId: '',
        pathParamValues: {},
        candidates: [],
        dataSourceConfigVersion: openApiDraft.dataSourceConfigVersion ?? source.configVersion ?? null,
      }),
    );

  const handlePreview = async () => {
    if (!openApiDraft.document) return;
    const request = (previewGeneration.current += 1);
    surface.setPreviewing(true);
    surface.setPreviewError('');
    invalidatePreview(draft);
    try {
      const result = await previewOpenApiImport({
        document: openApiDraft.document,
        dataSourceId: source.id,
        dataSourceConfigVersion: openApiDraft.dataSourceConfigVersion ?? source.configVersion ?? 0,
        operationKey: openApiDraft.operationKey.trim(),
        operationId: openApiDraft.operationId.trim() || undefined,
        pathParamValues: openApiDraft.pathParamValues,
      });
      // 旧响应到达：输入已变或有更新请求，直接丢弃，不写任何状态。
      if (request !== previewGeneration.current) return;
      const applied = applyPreviewResult(draft, source, openApiDraft, result);
      surface.setPreviewCandidates(applied.candidates);
      surface.setPreviewSnapshot(applied.snapshot);
      surface.setPreviewError(applied.error);
    } catch (error) {
      if (request !== previewGeneration.current) return;
      surface.setPreviewCandidates(null);
      surface.setPreviewSnapshot(null);
      surface.setPreviewError(error instanceof Error ? error.message : '预览失败');
    } finally {
      if (request === previewGeneration.current) surface.setPreviewing(false);
    }
  };

  const confirmPreview = () => {
    if (!previewSnapshot || previewError || !previewCandidates?.length) return;
    draft.setPreviewConfirmation(previewSnapshot);
  };

  return (
    <div className="dp-form-grid">
      <OpenApiDocumentPicker
        busy={busy || parsing}
        draft={openApiDraft}
        operations={operations}
        parseError={parseError}
        onDocument={handleDocument}
        onOperation={(operation) =>
          patch({
            operationKey: operation.operationKey,
            operationId: operation.operationId ?? '',
            pathParamValues: {},
          })
        }
        onOperationKeyChange={(value) => patch({ operationKey: value })}
      />
      <OpenApiOperationInputs busy={busy} draft={openApiDraft} patch={patch} />
      <OpenApiPathParamInputs busy={busy} draft={openApiDraft} patch={patch} />
      <OpenApiPreviewPanel
        busy={busy || previewing}
        disabled={!openApiDraft.document || !openApiDraft.operationKey.trim() || !templateParamsComplete(openApiDraft)}
        previewError={previewError}
        previewCandidates={previewCandidates}
        confirmed={samePreviewIdentity(draft.previewConfirmation, previewSnapshot)}
        onPreview={handlePreview}
        onConfirm={confirmPreview}
      />
      {draft.existing && <OpenApiBindingTargetInputs busy={busy} draft={openApiDraft} patch={patch} />}
    </div>
  );
}

/** 上传即 parse；失败只留固定提示，不把解析结果当作提交凭据。 */
async function loadOpenApiDocument(
  file: Blob | null,
  surface: ReturnType<typeof useOpenApiPreviewSurface>,
  resetDraft: () => void,
) {
  surface.setOperations([]);
  surface.setParseError('');
  surface.clearPreview();
  resetDraft();
  if (!file) return;
  surface.setParsing(true);
  try {
    const parsed = await parseOpenApiDocument(file);
    surface.setOperations(parsed.operations?.filter((op) => op.selectable && op.method === 'GET') ?? []);
    if (parsed.operations?.length) surface.setParseError('');
  } catch (error) {
    surface.setParseError(error instanceof Error ? error.message : '文档解析失败');
  } finally {
    surface.setParsing(false);
  }
}

/** 上传与候选 operation 选择：parse 结果仅供人工选择，不作为提交依据。 */
function OpenApiDocumentPicker({
  busy,
  draft,
  operations,
  parseError,
  onDocument,
  onOperation,
  onOperationKeyChange,
}: {
  busy: boolean;
  draft: OpenApiImportDraft;
  operations: { operationKey: string; operationId: string | null }[];
  parseError: string;
  onDocument: (file: Blob | null) => void;
  onOperation: (operation: { operationKey: string; operationId: string | null }) => void;
  onOperationKeyChange: (value: string) => void;
}) {
  return (
    <>
      <InputField label="OpenAPI 文档" hint="上传后立即解析以列出候选 GET 操作；保存时服务端会重新解析，不使用旧预览。">
        <input
          type="file"
          accept="application/json,.json,.yaml,.yml"
          disabled={busy}
          onChange={(event) => void onDocument(event.target.files?.[0] ?? null)}
        />
      </InputField>
      {operations.length > 0 && (
        <InputField label="候选操作" hint="来自本次文档解析；选择后自动带出操作标识。">
          <select
            value=""
            disabled={busy}
            onChange={(event) => {
              const found = operations.find((op) => op.operationKey === event.target.value);
              if (found) onOperation(found);
            }}
          >
            <option value="">{operations.length} 个候选 GET 操作…</option>
            {operations.map((op) => (
              <option key={op.operationKey} value={op.operationKey}>
                {op.operationKey}
              </option>
            ))}
          </select>
        </InputField>
      )}
      <InputField label="操作键" hint="格式为 METHOD 加规范路径，仅允许 GET。">
        <input
          value={draft.operationKey}
          disabled={busy}
          onChange={(event) => onOperationKeyChange(event.target.value)}
          placeholder="GET /players"
        />
      </InputField>
      {parseError && (
        <p className="dp-error" role="alert">
          {parseError}
        </p>
      )}
    </>
  );
}

/** 操作标识与数据源配置版本（source.configVersion 显式进入提交体）。 */
function OpenApiOperationInputs({
  busy,
  draft,
  patch,
}: {
  busy: boolean;
  draft: OpenApiImportDraft;
  patch: (next: Partial<OpenApiImportDraft>) => void;
}) {
  return (
    <>
      <InputField label="操作标识（可选）">
        <input
          value={draft.operationId}
          disabled={busy}
          onChange={(event) => patch({ operationId: event.target.value })}
        />
      </InputField>
      <InputField label="数据源配置版本">
        <input
          type="number"
          min={0}
          value={draft.dataSourceConfigVersion ?? ''}
          disabled={busy}
          onChange={(event) => patch({ dataSourceConfigVersion: Number(event.target.value) })}
        />
      </InputField>
    </>
  );
}

/** PATH-01：选中操作模板中的 path 参数逐一填写；服务端重算最终资源路径并核对登记目标。 */
function OpenApiPathParamInputs({
  busy,
  draft,
  patch,
}: {
  busy: boolean;
  draft: OpenApiImportDraft;
  patch: (next: Partial<OpenApiImportDraft>) => void;
}) {
  const names = templateParamNames(draft.operationKey);
  if (!names.length) return null;
  return (
    <>
      {names.map((name) => (
        <InputField key={name} label={`路径参数 ${name}`} hint="将代入模板计算最终资源路径，需与登记对象一致。">
          <input
            value={draft.pathParamValues[name] ?? ''}
            disabled={busy}
            onChange={(event) => patch({ pathParamValues: { ...draft.pathParamValues, [name]: event.target.value } })}
            placeholder={name}
          />
        </InputField>
      ))}
    </>
  );
}

/** 成功 preview 写入现有 mapping 草稿，并记下本次身份；失败或缺口不保留可确认快照。 */
function applyPreviewResult(
  draft: ReturnType<typeof useMappingDraft>,
  source: Connection,
  openApiDraft: OpenApiImportDraft,
  result: Awaited<ReturnType<typeof previewOpenApiImport>>,
) {
  const candidates = result.mappingCandidates ?? [];
  const version = openApiDraft.dataSourceConfigVersion ?? source.configVersion ?? null;
  const acceptable = previewAcceptable(result);
  if (acceptable) draft.setMapping(applyMappingCandidates(draft.logical, draft.mapping, candidates));
  const snapshot = acceptable
    ? previewIdentity({
        document: openApiDraft.document,
        operationKey: openApiDraft.operationKey,
        pathParamValues: openApiDraft.pathParamValues,
        configVersion: version,
        candidates,
      })
    : null;
  draft.setOpenApiDraft({
    ...openApiDraft,
    previewMissing: (result.missing?.length ?? 0) > 0,
    candidates: snapshot
      ? candidates.map((item) => ({
          sourceField: item.physical,
          suggestedType: item.valueType as DataField['type'],
          nullable: item.nullable,
        }))
      : [],
  });
  const error =
    result.status === 'FAILED'
      ? '预览失败，请修正文档或操作后重新预览'
      : !candidates.length
        ? '预览没有可确认的候选映射'
        : result.missing?.length
          ? '预览存在缺口，请按候选提示修正后再提交'
          : '';
  return { candidates, snapshot, error };
}

/** preview 人工确认面：候选写入现有 mapping 后，须再确认才允许保存。 */
function OpenApiPreviewPanel({
  busy,
  disabled,
  previewError,
  previewCandidates,
  confirmed,
  onPreview,
  onConfirm,
}: {
  busy: boolean;
  disabled: boolean;
  previewError: string;
  previewCandidates: OpenApiMappingCandidate[] | null;
  confirmed: boolean;
  onPreview: () => void;
  onConfirm: () => void;
}) {
  return (
    <div className="dp-openapi-preview">
      <button
        type="button"
        data-testid="openapi-preview"
        aria-label="预览候选映射"
        disabled={busy || disabled}
        onClick={() => void onPreview()}
      >
        {busy ? '正在预览…' : '预览候选映射'}
      </button>
      {previewError && (
        <p className="dp-error" role="alert">
          {previewError}
        </p>
      )}
      {confirmed && <p role="status">映射已人工确认</p>}
      {previewCandidates?.length && !previewError && !confirmed ? (
        <button type="button" disabled={busy} onClick={onConfirm}>
          确认候选映射
        </button>
      ) : null}
      {previewCandidates && (
        <table className="dp-table">
          <caption>候选映射（保存时服务端重新解析并重算候选）</caption>
          <thead>
            <tr>
              <th>字段</th>
              <th>类型</th>
              <th>可空</th>
            </tr>
          </thead>
          <tbody>
            {previewCandidates.map((candidate) => (
              <tr key={candidate.physical}>
                <td>{candidate.physical}</td>
                <td>{candidate.valueType}</td>
                <td>{candidate.nullable ? '是' : '否'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  );
}

/** A1 显式目标：bindingId/bindingVersion 成对提交，缺省为 A2 新建绑定。 */
function OpenApiBindingTargetInputs({
  busy,
  draft,
  patch,
}: {
  busy: boolean;
  draft: OpenApiImportDraft;
  patch: (next: Partial<OpenApiImportDraft>) => void;
}) {
  return (
    <>
      <InputField label="绑定标识" hint="填写则更新该绑定；留空则为同一数据集新建绑定。">
        <input
          type="number"
          min={1}
          value={draft.bindingId ?? ''}
          disabled={busy}
          onChange={(event) => patch({ bindingId: event.target.value ? Number(event.target.value) : null })}
        />
      </InputField>
      <InputField label="绑定版本" hint="更新绑定时必填，用于拒绝陈旧版本。">
        <input
          type="number"
          min={0}
          value={draft.bindingVersion ?? ''}
          disabled={busy}
          onChange={(event) => patch({ bindingVersion: event.target.value ? Number(event.target.value) : null })}
        />
      </InputField>
    </>
  );
}

function DatasetChoice({ draft }: { draft: ReturnType<typeof useMappingDraft> }) {
  const { remote, created, datasetId, setDatasetId, changeMapping, existing, name, setName, key, setKey } = draft;
  return (
    <>
      <InputField label="业务数据集">
        <select
          disabled={!!created}
          value={datasetId || ''}
          onChange={(event) => {
            setDatasetId(Number(event.target.value) || null);
            changeMapping({});
          }}
        >
          <option value="">创建新数据集</option>
          {remote.value?.map((item) => (
            <option key={item.id} value={item.id}>
              {item.name}
            </option>
          ))}
        </select>
      </InputField>
      {!existing && (
        <div className="dp-form-grid">
          <InputField label="数据集名称">
            <input
              required
              value={name}
              onChange={(event) => setName(event.target.value)}
              placeholder="例如：玩家信息"
            />
          </InputField>
          <InputField label="数据集标识" hint="用于在页面与查询中引用，如 players。">
            <input
              required
              pattern="[a-zA-Z][a-zA-Z0-9_.-]{0,79}"
              value={key}
              onChange={(event) => setKey(event.target.value)}
              placeholder="players"
            />
          </InputField>
        </div>
      )}
    </>
  );
}
