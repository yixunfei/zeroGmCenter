import type { Condition, PageField, ParamBinding } from './pageSchema';
import { numericFieldError } from './pageNumericFields';
import { choiceFieldError, multipleChoice } from './pageChoiceFields';
import { dateRangeError } from './pageDateRanges';
import { repeatableConfigError } from './pageRepeatableFields';

type Values = Record<string, unknown>;
export const FIELD_RULES = ['visibleWhen', 'disabledWhen', 'requiredWhen'] as const;
const operators = new Set<Condition['op']>(['eq', 'ne', 'in', 'notIn', 'empty', 'notEmpty']);
const parameterSources = new Set<ParamBinding['source']>(['static', 'scope', 'url', 'field', 'output']);

export function emptyFormValue(value: unknown) {
  return value == null || value === '' || (Array.isArray(value) && value.length === 0);
}

function matchesList(actual: unknown, values: unknown[]) {
  return Array.isArray(actual) ? actual.some((value) => values.includes(value)) : values.includes(actual);
}

export function matchesCondition(condition: Condition | undefined, values: Values) {
  if (!condition) return true;
  const actual =
    condition.field && Object.prototype.hasOwnProperty.call(values, condition.field)
      ? values[condition.field]
      : undefined;
  switch (condition.op) {
    case 'eq':
      return actual === condition.value;
    case 'ne':
      return actual !== condition.value;
    case 'in':
      return Array.isArray(condition.value) && matchesList(actual, condition.value);
    case 'notIn':
      return Array.isArray(condition.value) && !matchesList(actual, condition.value);
    case 'empty':
      return emptyFormValue(actual);
    case 'notEmpty':
      return !emptyFormValue(actual);
    default:
      return true;
  }
}

function dependencies(field: PageField) {
  return FIELD_RULES.flatMap((key) => (field[key] ? [field[key]] : []));
}

function formOrder(fields: PageField[]) {
  const byKey = new Map(fields.map((field) => [field.key, field]));
  if (byKey.size !== fields.length) throw new Error('表单字段标识不能重复');
  const sorted = new Set<PageField>();
  const visiting = new Set<PageField>();
  function visit(field: PageField) {
    if (sorted.has(field)) return;
    if (visiting.has(field)) throw new Error(`表单联动包含循环依赖（${field.label || field.key}）`);
    visiting.add(field);
    const scale = field.decimalPlaces;
    if (field.type === 'money' && scale !== undefined && (!Number.isSafeInteger(scale) || scale < 0))
      throw new Error(`金额小数位配置无效（${field.label || field.key}）`);
    const numericError = numericFieldError(field, field.defaultValue);
    if (numericError) throw new Error(numericError);
    const choiceError = choiceFieldError(field);
    if (choiceError) throw new Error(choiceError);
    if (field.type === 'dateRange' && field.rangeMode !== undefined && !['date', 'datetime'].includes(field.rangeMode))
      throw new Error(`日期范围配置无效（${field.label || field.key}）`);
    const rangeError = dateRangeError(field, field.defaultValue);
    if (rangeError) throw new Error(rangeError);
    const repeatableError = repeatableConfigError(field);
    if (repeatableError) throw new Error(repeatableError);
    if (field.type === 'attachment' && (field.defaultValue != null || field.remote))
      throw new Error(`附件需要现场上传（${field.label || field.key}）`);
    if (
      ['playerSelect', 'zoneSelect', 'itemSelect'].includes(field.type) &&
      field.defaultValue != null &&
      field.defaultValue !== ''
    )
      throw new Error(`请在当前游戏范围选择目标（${field.label || field.key}）`);
    if (field.type === 'itemSelect' && (!field.itemOptionsModule?.trim() || field.itemOptionsModule.length > 200))
      throw new Error(`请选择物品目录读取模块（${field.label || field.key}）`);
    for (const rule of dependencies(field)) {
      const source = rule.field && byKey.get(rule.field);
      if (!source || !operators.has(rule.op) || (['in', 'notIn'].includes(rule.op) && !Array.isArray(rule.value)))
        throw new Error(`表单联动条件无效（${field.label || field.key}）`);
      if (multipleChoice(source.type) && (rule.op === 'eq' || rule.op === 'ne'))
        throw new Error(`多选字段使用列表或空值条件（${source.label || source.key}）`);
      if (source.type === 'dateRange' && rule.op !== 'empty' && rule.op !== 'notEmpty')
        throw new Error(`日期范围使用空值条件（${source.label || source.key}）`);
      if (source.type === 'repeatable' && rule.op !== 'empty' && rule.op !== 'notEmpty')
        throw new Error(`明细表单使用空值条件（${source.label || source.key}）`);
      if (source.type === 'attachment' && rule.op !== 'empty' && rule.op !== 'notEmpty')
        throw new Error(`附件使用空值条件（${source.label || source.key}）`);
      visit(source);
    }
    const lookup = field.remote?.options;
    const validation = field.remote?.validation;
    if (
      field.type === 'treeSelect' &&
      (!lookup?.parentField?.trim() || new Set([lookup.valueField, lookup.labelField, lookup.parentField]).size !== 3)
    )
      throw new Error(`树选择需要独立的标识、名称和父节点字段（${field.label || field.key}）`);
    if (
      lookup &&
      (!['select', 'treeSelect'].includes(field.type) ||
        !lookup.path.trim() ||
        !lookup.valueField.trim() ||
        !lookup.labelField.trim())
    )
      throw new Error(`远程选项配置无效（${field.label || field.key}）`);
    for (const remote of [lookup, validation]) {
      if (remote && (!remote.moduleKey.trim() || !remote.parameter.trim() || !remote.path.trim()))
        throw new Error(`远程模块配置无效（${field.label || field.key}）`);
    }
    if (lookup?.fromField) {
      const source = byKey.get(lookup.fromField);
      if (!source || source.type === 'password' || source.type === 'attachment')
        throw new Error(`远程选项引用的字段无效（${field.label || field.key}）`);
      visit(source);
    }
    if (validation && field.type === 'password')
      throw new Error(`密码字段无法使用远程校验（${field.label || field.key}）`);
    if (lookup && !emptyFormValue(field.defaultValue))
      throw new Error(`远程选项需要在表单中选择（${field.label || field.key}）`);
    visiting.delete(field);
    sorted.add(field);
  }
  fields.forEach(visit);
  return sorted;
}

export function formRuleError(fields: PageField[], params?: Record<string, ParamBinding>) {
  try {
    formOrder(fields);
    const keys = new Set(fields.map((field) => field.key));
    for (const [key, binding] of Object.entries(params ?? {})) {
      if (
        !key.trim() ||
        !binding ||
        !parameterSources.has(binding.source) ||
        (binding.source === 'field' && (!binding.key || !keys.has(binding.key))) ||
        (binding.source === 'output' &&
          (!binding.key?.trim() || !binding.componentId?.trim() || binding.value !== undefined || keys.has(key))) ||
        (['scope', 'url'].includes(binding.source) && !binding.key?.trim())
      )
        return `参数绑定无效（${key}）`;
    }
  } catch (failure) {
    return (failure as Error).message;
  }
}

export function evaluateForm(fields: PageField[], values: Values) {
  const active: Values = Object.create(null);
  const visible = new Map<string, PageField & { disabled: boolean }>();
  for (const field of formOrder(fields)) {
    if (!matchesCondition(field.visibleWhen, active)) continue;
    const disabled = !!field.disabledWhen && matchesCondition(field.disabledWhen, active);
    const required = Boolean(field.required || (field.requiredWhen && matchesCondition(field.requiredWhen, active)));
    visible.set(field.key, { ...field, disabled, required: !disabled && required });
    if (!disabled && (!field.remote?.options?.fromField || !emptyFormValue(active[field.remote.options.fromField])))
      active[field.key] = values[field.key];
  }
  return { active, visible: fields.flatMap(({ key }) => visible.get(key) ?? []) };
}

export function changeFormValue(fields: PageField[], values: Values, key: string, value: unknown) {
  const next = { ...values, [key]: value };
  const changed = new Set([key]);
  for (const field of formOrder(fields)) {
    if (field.remote?.options?.fromField && changed.has(field.remote.options.fromField)) {
      next[field.key] = '';
      changed.add(field.key);
    }
  }
  return next;
}
