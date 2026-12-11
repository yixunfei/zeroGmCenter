import { Plus, X } from 'lucide-react';
import type { DataField, Filter } from '../types';
import { selectableFilterFields } from './filterGroups';
import { RelativeTimeEditor } from './RelativeTimeEditor';
import { defaultRelativeTime } from './relativeTime';

export const operators: [Filter['operator'], string][] = [
  ['EQ', '等于'],
  ['NE', '不等于'],
  ['GT', '大于'],
  ['GTE', '大于等于'],
  ['LT', '小于'],
  ['LTE', '小于等于'],
  ['IN', '属于候选值'],
  ['IS_NULL', '为空'],
  ['NOT_NULL', '不为空'],
  ['IN_RELATIVE_TIME', '相对时间'],
];

export function FilterEditor({
  fields,
  value,
  onChange,
  label = '筛选条件',
  addLabel = '添加条件',
  maxConditions = 10,
  allowRelativeTime = false,
}: {
  fields: DataField[];
  value: Filter[];
  onChange: (filters: Filter[]) => void;
  label?: string;
  addLabel?: string;
  maxConditions?: number;
  allowRelativeTime?: boolean;
}) {
  const selectable = selectableFilterFields(fields);
  const update = (index: number, patch: Partial<Filter>) =>
    onChange(value.map((item, i) => (i === index ? { ...item, ...patch } : item)));
  return (
    <fieldset className="dp-filter-editor">
      <legend>{label}</legend>
      {value.some((filter) => selectable.some((field) => field.name === filter.field && field.filterOnly)) && (
        <p className="dp-help">同一个嵌套数组的条件须由同一个元素满足。</p>
      )}
      {value.map((filter, index) => {
        const field = fields.find((candidate) => candidate.name === filter.field);
        const relative = filter.operator === 'IN_RELATIVE_TIME';
        return (
          <div className={relative ? 'dp-filter-row dp-filter-row-relative' : 'dp-filter-row'} key={index}>
            <select
              aria-label={`${label}字段 ${index + 1}`}
              value={filter.field}
              onChange={(event) =>
                update(index, { field: event.target.value, operator: 'EQ', value: '', relativeTime: undefined })
              }
            >
              {selectable.map((field) => (
                <option key={field.name} value={field.name}>
                  {field.name}
                  {field.filterOnly ? '（嵌套）' : ''}
                </option>
              ))}
            </select>
            <select
              aria-label={`${label}比较 ${index + 1}`}
              value={filter.operator}
              onChange={(event) => {
                const operator = event.target.value as Filter['operator'];
                if (operator === 'IN_RELATIVE_TIME') {
                  update(index, { operator, value: null, relativeTime: defaultRelativeTime });
                } else {
                  const currentHasValue = !['IN', 'IN_RELATIVE_TIME', 'IS_NULL', 'NOT_NULL'].includes(filter.operator);
                  let value = currentHasValue ? filter.value : '';
                  if (operator === 'IN') value = [];
                  if (operator === 'IS_NULL' || operator === 'NOT_NULL') value = null;
                  update(index, { operator, value, relativeTime: undefined });
                }
              }}
            >
              {operators
                .filter(
                  ([op]) => op !== 'IN_RELATIVE_TIME' || relative || (allowRelativeTime && field?.type === 'DATETIME'),
                )
                .map(([op, label]) => (
                  <option
                    key={op}
                    value={op}
                    disabled={field?.type === 'BOOLEAN' && ['GT', 'GTE', 'LT', 'LTE'].includes(op)}
                  >
                    {label}
                  </option>
                ))}
            </select>
            {filter.operator === 'IN' ? (
              <textarea
                aria-label={`${label}值 ${index + 1}`}
                rows={2}
                placeholder="每行一个候选值，日期时间使用 ISO 8601"
                value={Array.isArray(filter.value) ? filter.value.join('\n') : ''}
                onChange={(event) =>
                  update(index, { value: event.target.value === '' ? [] : event.target.value.split(/\r?\n/) })
                }
              />
            ) : (
              !relative &&
              !['IS_NULL', 'NOT_NULL'].includes(filter.operator) && (
                <FilterValue
                  field={field}
                  value={filter.value}
                  label={`${label}值 ${index + 1}`}
                  onChange={(value) => update(index, { value })}
                />
              )
            )}
            <button
              type="button"
              aria-label={`移除${label} ${index + 1}`}
              onClick={() => onChange(value.filter((_, i) => i !== index))}
            >
              <X size={16} />
            </button>
            {relative && (
              <RelativeTimeEditor
                label={`${label} ${index + 1} 相对时间`}
                value={filter.relativeTime ?? defaultRelativeTime}
                onChange={(relativeTime) => update(index, { relativeTime })}
              />
            )}
          </div>
        );
      })}
      <button
        type="button"
        className="dp-add"
        disabled={value.length >= maxConditions || !selectable.length}
        onClick={() => onChange([...value, { field: selectable[0].name, operator: 'EQ', value: '' }])}
      >
        <Plus size={14} />
        {addLabel}
      </button>
    </fieldset>
  );
}

export function FilterValue({
  field,
  value,
  onChange,
  label,
}: {
  field?: DataField;
  value: unknown;
  onChange: (value: unknown) => void;
  label: string;
}) {
  if (field?.type === 'BOOLEAN')
    return (
      <select
        aria-label={label}
        value={String(value)}
        onChange={(event) => onChange(event.target.value === '' ? '' : event.target.value === 'true')}
      >
        <option value="">请选择</option>
        <option value="true">是</option>
        <option value="false">否</option>
      </select>
    );
  if (field?.type === 'DATETIME')
    return (
      <input
        aria-label={label}
        type="datetime-local"
        value={toLocalInput(value)}
        onChange={(event) => onChange(fromLocalInput(event.target.value))}
      />
    );
  return (
    <input
      aria-label={label}
      type={field?.type === 'DATE' ? 'date' : ['INTEGER', 'DECIMAL'].includes(field?.type || '') ? 'number' : 'text'}
      step="any"
      value={value == null ? '' : String(value)}
      onChange={(event) => onChange(event.target.value)}
      placeholder="请输入比较值"
    />
  );
}

function toLocalInput(value: unknown): string {
  if (typeof value !== 'string' || !value) return '';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return '';
  const offset = date.getTimezoneOffset() * 60_000;
  return new Date(date.getTime() - offset).toISOString().slice(0, 16);
}

function fromLocalInput(value: string): string {
  return value ? new Date(value).toISOString() : '';
}
