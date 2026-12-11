import type { Binding, DataField, ValueType } from '../types';
import type { OpenApiMappingCandidate, OpenApiPreviewResult, OpenApiSubmitInput } from '../api';

/**
 * 最小向导接线（D06 §6.4 切片 C）：只把已接受 parse/preview 的候选填入现有登记表单。
 * 不持久化草稿；服务端重新解析文档并重算候选。A1/A2/B 的绑定目标差异显式保留在提交体中：
 * B = CREATE_NEW（无 datasetId/bindingId）；A2 = EXISTING 无 bindingId 新建绑定；
 * A1 = EXISTING 且 bindingId/bindingVersion 成对。导入失败保持导入模式（不清空草稿），
 * 要求重新上传/重解析后重试，不回退普通 createDataset/saveBinding。
 */
export type OpenApiCandidate = {
  sourceField: string;
  suggestedType: DataField['type'];
  nullable: boolean;
};

export type OpenApiImportDraft = {
  document: Blob | null;
  /** source.configVersion 显式进入草稿与提交体；服务端在 metadata 前核对。 */
  dataSourceConfigVersion: number | null;
  operationKey: string;
  operationId: string;
  itemsField: string;
  candidates: OpenApiCandidate[];
  /** 最近一次可展示 preview 的候选缺口；非空则不得确认或提交。 */
  previewMissing: boolean;
  /** 选中 operation 模板参数的取值（PATH-01）：{id} → "one"；服务端重算最终资源路径。 */
  pathParamValues: Record<string, string>;
  /** A1 更新既有绑定；缺省则为 A2 新建绑定或 B 新建数据集。 */
  bindingId: number | null;
  bindingVersion: number | null;
};

/** 仅内存的 preview 身份；不是提交凭据，submit 仍由服务端重解析。 */
export type OpenApiPreviewIdentity = {
  documentToken: string;
  operationKey: string;
  pathParamValues: Record<string, string>;
  configVersion: number;
  candidateDigest: string;
};

const VALUE_TYPES = new Set<string>([
  'STRING',
  'INTEGER',
  'DECIMAL',
  'BOOLEAN',
  'DATE',
  'DATETIME',
  'OBJECT',
  'ARRAY',
  'UNKNOWN',
]);

/** 文档身份只取名称、大小与修改时间，不读取文档内容。 */
export function documentToken(document: Blob | null): string {
  if (!document) return '';
  const named = document as File;
  return `${named.name ?? ''}:${document.size}:${named.lastModified ?? 0}`;
}

/** 候选快照摘要：稳定排序后的 physical/类型/可空，不含枚举原文。 */
export function candidateDigest(candidates: { physical: string; valueType: string; nullable: boolean }[]): string {
  return [...candidates]
    .map((item) => `${item.physical}\u0000${item.valueType}\u0000${item.nullable ? 1 : 0}`)
    .sort()
    .join('\n');
}

export function previewIdentity(args: {
  document: Blob | null;
  operationKey: string;
  pathParamValues: Record<string, string>;
  configVersion: number | null;
  candidates: { physical: string; valueType: string; nullable: boolean }[];
}): OpenApiPreviewIdentity | null {
  if (!args.document || args.configVersion == null || !args.operationKey.trim()) return null;
  const names = templateParamNames(args.operationKey);
  const pathParamValues = names.reduce<Record<string, string>>((values, name) => {
    values[name] = (args.pathParamValues[name] ?? '').trim();
    return values;
  }, {});
  return {
    documentToken: documentToken(args.document),
    operationKey: args.operationKey.trim(),
    pathParamValues,
    configVersion: args.configVersion,
    candidateDigest: candidateDigest(args.candidates),
  };
}

export function samePreviewIdentity(
  left: OpenApiPreviewIdentity | null,
  right: OpenApiPreviewIdentity | null,
): boolean {
  if (!left || !right) return false;
  return (
    left.documentToken === right.documentToken &&
    left.operationKey === right.operationKey &&
    left.configVersion === right.configVersion &&
    left.candidateDigest === right.candidateDigest &&
    JSON.stringify(left.pathParamValues) === JSON.stringify(right.pathParamValues)
  );
}

function asValueType(value: string): ValueType {
  return VALUE_TYPES.has(value) ? (value as ValueType) : 'UNKNOWN';
}

/**
 * 把本次服务端候选写入现有 mapping 草稿：已选且仍在候选值域内的项保留，
 * 否则按同名字段取候选初值；候选外项清除。不建立平行映射模型。
 */
export function applyMappingCandidates(
  logical: DataField[],
  current: Record<string, string>,
  candidates: OpenApiMappingCandidate[],
): Record<string, string> {
  const allowed = new Map<string, OpenApiMappingCandidate>();
  for (const candidate of candidates) {
    if (candidate.physical && !allowed.has(candidate.physical)) allowed.set(candidate.physical, candidate);
  }
  const mapping: Record<string, string> = {};
  for (const field of logical) {
    const selected = current[field.name];
    const kept = selected ? allowed.get(selected) : undefined;
    if (kept && asValueType(kept.valueType) === field.type) {
      mapping[field.name] = selected;
      continue;
    }
    const suggested = [...allowed.values()].find(
      (item) =>
        asValueType(item.valueType) === field.type && (item.logical === field.name || item.physical === field.name),
    );
    if (suggested) mapping[field.name] = suggested.physical;
  }
  return mapping;
}

/** 非 FAILED 且有候选、无缺口才是可确认的成功 preview。 */
export function previewAcceptable(result: OpenApiPreviewResult): boolean {
  return result.status !== 'FAILED' && (result.mappingCandidates?.length ?? 0) > 0 && !result.missing?.length;
}

export const emptyOpenApiImportDraft = (): OpenApiImportDraft => ({
  document: null,
  dataSourceConfigVersion: null,
  operationKey: '',
  operationId: '',
  itemsField: '',
  candidates: [],
  previewMissing: false,
  pathParamValues: {},
  bindingId: null,
  bindingVersion: null,
});

/** 冲突或失败后清掉本地选择，允许重新上传并重解析。 */
export function clearOpenApiImportDraft(): OpenApiImportDraft {
  return emptyOpenApiImportDraft();
}

/** 选中 operationKey（"GET /players/{id}"）中的模板参数名列表。 */
export function templateParamNames(operationKey: string): string[] {
  const names: string[] = [];
  const pattern = /\{([^}]+)\}/g;
  let match: RegExpExecArray | null;
  while ((match = pattern.exec(operationKey)) != null) {
    names.push(match[1]);
  }
  return names;
}

/** 全部模板参数均已填写非空值时才允许提交（服务端仍独立重算并核对）。 */
export function templateParamsComplete(draft: OpenApiImportDraft): boolean {
  return templateParamNames(draft.operationKey).every((name) => (draft.pathParamValues[name] ?? '').trim() !== '');
}

export function openApiSubmitInput(args: {
  draft: OpenApiImportDraft;
  sourceId: number;
  gameId: number;
  datasetId: number | null;
  datasetName: string;
  datasetKey: string;
  fields: DataField[];
  binding: Omit<Binding, 'id'>;
}): OpenApiSubmitInput | 'incomplete' {
  const { draft } = args;
  if (!draft.document || draft.dataSourceConfigVersion == null || !draft.operationKey.trim()) {
    return 'incomplete';
  }
  if (!templateParamsComplete(draft)) {
    return 'incomplete';
  }
  const createNew = args.datasetId == null;
  const pathParams = templateParamNames(draft.operationKey).reduce<Record<string, string>>(
    (values, name) => ({ ...values, [name]: draft.pathParamValues[name].trim() }),
    {},
  );
  return {
    document: draft.document,
    dataSourceId: args.sourceId,
    dataSourceConfigVersion: draft.dataSourceConfigVersion,
    operationKey: draft.operationKey.trim(),
    operationId: draft.operationId.trim() || undefined,
    pathParamValues: Object.keys(pathParams).length > 0 ? pathParams : undefined,
    datasetMode: createNew ? 'CREATE_NEW' : 'EXISTING',
    datasetId: createNew ? undefined : (args.datasetId ?? undefined),
    bindingId: createNew ? undefined : (draft.bindingId ?? undefined),
    bindingVersion: createNew ? undefined : (draft.bindingVersion ?? undefined),
    dataset: createNew
      ? { gameId: args.gameId, key: args.datasetKey, name: args.datasetName, fields: args.fields }
      : undefined,
    binding: args.binding,
  };
}
