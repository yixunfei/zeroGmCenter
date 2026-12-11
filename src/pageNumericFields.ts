import type { PageField } from './pageSchema';

const integer = /^-?\d+$/;
const decimal = /^-?\d+(?:\.(\d+))?$/;
export const DEFAULT_MONEY_PLACES = 2;

export function readInteger(input: string) {
  if (integer.test(input) && Number.isSafeInteger(Number(input))) return Number(input);
  return input;
}

export function numericFieldError(field: PageField, value: unknown) {
  const label = field.label || field.key;
  if (value == null || value === '') return;
  if (field.type === 'integer' && (typeof value !== 'number' || !Number.isSafeInteger(value)))
    return `${label}需要有效整数`;
  if (field.type === 'decimal' || field.type === 'money') {
    const fractional = typeof value === 'string' ? decimal.exec(value) : null;
    if (!fractional) return `${label}需要有效小数`;
    const scale = field.decimalPlaces ?? DEFAULT_MONEY_PLACES;
    if (field.type === 'money' && (fractional[1]?.length ?? 0) > scale) return `${label}最多支持 ${scale} 位小数`;
  }
}
