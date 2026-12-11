import type { ChangeEvent } from 'react';
import type { FieldType, PageField } from '../pageSchema';
import { readInteger } from '../pageNumericFields';
import { booleanChoice } from '../pageChoiceFields';
import { PageChoiceGroup } from './PageChoiceGroup';
import { PageDateRangeField } from './PageDateRangeField';

const inputTypes: Partial<Record<FieldType, string>> = {
  number: 'number',
  password: 'password',
  checkbox: 'checkbox',
  switch: 'checkbox',
  date: 'date',
  datetime: 'datetime-local',
};

function Field({
  field,
  value,
  onChange,
}: {
  field: PageField & { disabled: boolean };
  value: unknown;
  onChange: (value: unknown) => void;
}) {
  const common = {
    'aria-label': field.label || field.key,
    name: field.key,
    required: field.required,
    disabled: field.disabled,
    placeholder: field.placeholder,
    value: value == null ? '' : String(value),
    onChange: (event: ChangeEvent<HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement>) => {
      const target = event.currentTarget;
      if (booleanChoice(field.type) && target instanceof HTMLInputElement) onChange(target.checked);
      else if (field.type === 'number' && target.value !== '') onChange(Number(target.value));
      else if (field.type === 'integer') onChange(readInteger(target.value));
      else onChange(target.value);
    },
  };
  if (field.type === 'multiSelect')
    return (
      <select
        {...common}
        multiple
        size={Math.max(2, Math.min(field.options?.length ?? 2, 6))}
        value={Array.isArray(value) ? value : []}
        onChange={(event) => onChange(Array.from(event.currentTarget.selectedOptions, (option) => option.value))}
      >
        {(field.options || []).map((option) => (
          <option key={option} value={option}>
            {option}
          </option>
        ))}
      </select>
    );
  if (field.type === 'select')
    return (
      <select {...common}>
        <option value="">请选择</option>
        {(field.options || []).map((option) => (
          <option key={option} value={option}>
            {option}
          </option>
        ))}
      </select>
    );
  if (field.type === 'textarea') return <textarea {...common} rows={4} />;
  return (
    <input
      {...common}
      role={field.type === 'switch' ? 'switch' : undefined}
      type={inputTypes[field.type] || 'text'}
      inputMode={
        field.type === 'integer' ? 'numeric' : ['decimal', 'money'].includes(field.type) ? 'decimal' : undefined
      }
      checked={booleanChoice(field.type) ? Boolean(value) : undefined}
    />
  );
}

export function PageInputField({
  field,
  value,
  onChange,
}: {
  field: PageField & { disabled: boolean };
  value: unknown;
  onChange: (value: unknown) => void;
}) {
  if (field.type === 'radio' || field.type === 'checkboxGroup')
    return <PageChoiceGroup field={field} value={value} onChange={onChange} />;
  if (field.type === 'dateRange') return <PageDateRangeField field={field} value={value} onChange={onChange} />;
  return (
    <label>
      {field.label || field.key}
      <Field field={field} value={value} onChange={onChange} />
      {field.help && <small className="muted">{field.help}</small>}
    </label>
  );
}
