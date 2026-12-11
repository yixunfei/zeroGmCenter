import { dateRangeParts } from '../pageDateRanges';
import type { PageField } from '../pageSchema';

export function PageDateRangeField({
  field,
  value,
  onChange,
}: {
  field: PageField & { disabled: boolean };
  value: unknown;
  onChange: (value: unknown) => void;
}) {
  const title = field.label || field.key;
  const range = dateRangeParts(value) ?? { from: '', to: '' };
  const type = field.rangeMode === 'datetime' ? 'datetime-local' : 'date';
  return (
    <fieldset className="page-date-range" disabled={field.disabled}>
      <legend>{title}</legend>
      {(['from', 'to'] as const).map((key) => {
        const label = key === 'from' ? '开始' : '结束';
        return (
          <label key={key}>
            {label}
            <input
              type={type}
              aria-label={`${title} ${label}`}
              required={field.required}
              value={range[key]}
              onChange={(event) => {
                const next = { ...range, [key]: event.currentTarget.value };
                onChange(next.from || next.to ? next : '');
              }}
            />
          </label>
        );
      })}
      {field.help && <small className="muted">{field.help}</small>}
    </fieldset>
  );
}
