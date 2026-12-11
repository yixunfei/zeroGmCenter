import { booleanChoice, multipleChoice } from './pageChoiceFields';
import { numericFieldError } from './pageNumericFields';
import type { FieldType, PageField } from './pageSchema';

export const DEFAULT_REPEATABLE_LIMIT = 20;
export const REPEATABLE_FIELD_LABELS = {
  text: '文本',
  integer: '整数',
  decimal: '精确小数',
  switch: '开关',
  select: '下拉',
  itemSelect: '物品选择',
} as const;

type Row = Record<string, unknown>;

export function initialFieldValue({ type, defaultValue, itemFields }: PageField): unknown {
  if (type === 'repeatable')
    return (repeatableRows(defaultValue) ?? []).map((row) => ({ ...newRepeatableRow(itemFields ?? []), ...row }));
  return defaultValue ?? (booleanChoice(type) ? false : multipleChoice(type) ? [] : '');
}

export function newRepeatableRow(fields: PageField[]) {
  return Object.fromEntries(fields.map((field) => [field.key, initialFieldValue(field)]));
}

function simpleItem(type: FieldType) {
  return Object.prototype.hasOwnProperty.call(REPEATABLE_FIELD_LABELS, type);
}

export function repeatableConfigError(field: PageField) {
  if (field.type !== 'repeatable') return;
  const label = field.label || field.key;
  const limit = field.maxItems ?? DEFAULT_REPEATABLE_LIMIT;
  if (!Number.isSafeInteger(limit) || limit < 1) return `${label}的最大条数无效`;
  const items = field.itemFields;
  if (
    !Array.isArray(items) ||
    !items.length ||
    items.some((item) => !item?.key?.trim()) ||
    new Set(items.map(({ key }) => key)).size !== items.length
  )
    return `${label}需要有效且不重复的子字段`;
  for (const item of items) {
    if (
      !item.label?.trim() ||
      !simpleItem(item.type) ||
      item.remote ||
      item.visibleWhen ||
      item.disabledWhen ||
      item.requiredWhen
    )
      return `${label}包含不支持的子字段配置`;
    if (
      item.type === 'select' &&
      (!Array.isArray(item.options) ||
        !item.options.length ||
        new Set(item.options).size !== item.options.length ||
        item.options.some((option) => typeof option !== 'string' || !option.trim()))
    )
      return `${item.label}需要有效且不重复的选项`;
    if (item.type === 'itemSelect' && (!item.itemOptionsModule?.trim() || item.itemOptionsModule.length > 200))
      return `${item.label}需要指定物品目录读取模块`;
    const error = itemError(item, item.defaultValue, false);
    if (error) return error;
  }
  return repeatableFieldError(field, field.defaultValue, false);
}

function itemError(item: PageField, value: unknown, requireValue: boolean) {
  const label = item.label || item.key;
  if (value == null || value === '') return requireValue && item.required ? `${label}不能为空` : undefined;
  if (item.type === 'switch' && typeof value !== 'boolean') return `${label}需要布尔值`;
  if (item.type === 'text' && typeof value !== 'string') return `${label}需要文本`;
  if (item.type === 'select' && (typeof value !== 'string' || !item.options?.includes(value)))
    return `${label}的选项无效`;
  if (item.type === 'itemSelect' && (!requireValue || typeof value !== 'string' || !value.trim()))
    return `${label}需要在当前环境选择物品`;
  return numericFieldError(item, value);
}

export function repeatableRows(value: unknown): Row[] | undefined {
  if (Array.isArray(value) && value.every((row) => row && typeof row === 'object' && !Array.isArray(row))) return value;
}

export function repeatableFieldError(field: PageField, value: unknown, requireValues = true) {
  if (field.type !== 'repeatable' || value == null || value === '') return;
  const label = field.label || field.key;
  const rows = repeatableRows(value);
  if (!rows || rows.length > (field.maxItems ?? DEFAULT_REPEATABLE_LIMIT)) return `${label}的明细条数无效`;
  const items = field.itemFields ?? [];
  const keys = new Set(items.map(({ key }) => key));
  for (const [index, row] of rows.entries()) {
    if (Object.keys(row).some((key) => !keys.has(key))) return `${label}第 ${index + 1} 行包含无效字段`;
    for (const item of items) {
      const error = itemError(item, row[item.key], requireValues);
      if (error) return `${label}第 ${index + 1} 行 ${error}`;
    }
  }
}
