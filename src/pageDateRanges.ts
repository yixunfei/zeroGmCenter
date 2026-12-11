import type { PageField } from './pageSchema';

export type DateRangeMode = 'date' | 'datetime';
export type DateRange = { from: string; to: string };

const date = /^\d{4}-\d{2}-\d{2}$/;
const localDateTime = /^\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):[0-5]\d(?::[0-5]\d(?:\.\d{1,3})?)?$/;

export function dateRangeParts(value: unknown): DateRange | undefined {
  if (!value || typeof value !== 'object' || Array.isArray(value) || Object.keys(value).length !== 2) return;
  const { from, to } = value as Partial<DateRange>;
  if (typeof from === 'string' && typeof to === 'string') return { from, to };
}

function rangeTime(value: string, mode: DateRangeMode) {
  if (!(mode === 'datetime' ? localDateTime : date).test(value)) return NaN;
  const day = value.slice(0, 10);
  const midnight = Date.parse(`${day}T00:00:00Z`);
  if (day.startsWith('0000') || !Number.isFinite(midnight) || new Date(midnight).toISOString().slice(0, 10) !== day)
    return NaN;
  return mode === 'datetime' ? Date.parse(`${value}Z`) : midnight;
}

export function dateRangeError(field: PageField, value: unknown) {
  if (field.type !== 'dateRange' || value == null || value === '') return;
  const label = field.label || field.key;
  const range = dateRangeParts(value);
  if (!range?.from || !range.to) return `${label}需要完整的开始和结束日期`;
  const mode = field.rangeMode ?? 'date';
  const from = rangeTime(range.from, mode);
  const to = rangeTime(range.to, mode);
  if (!Number.isFinite(from) || !Number.isFinite(to)) return `${label}的日期格式无效`;
  if (from > to) return `${label}的结束日期不能早于开始日期`;
}
