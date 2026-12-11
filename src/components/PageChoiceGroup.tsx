import type { PageField } from '../pageSchema';

export function PageChoiceGroup({
  field,
  value,
  onChange,
}: {
  field: PageField & { disabled: boolean };
  value: unknown;
  onChange: (value: unknown) => void;
}) {
  const radio = field.type === 'radio';
  const selected = Array.isArray(value) ? value : [];
  const options = field.options ?? [];
  return (
    <fieldset className="page-choice-group" disabled={field.disabled}>
      <legend>{field.label || field.key}</legend>
      {options.map((option) => (
        <label className="checkbox-label" key={option}>
          <input
            type={radio ? 'radio' : 'checkbox'}
            name={field.key}
            value={option}
            checked={radio ? value === option : selected.includes(option)}
            required={radio && field.required}
            onChange={(event) => {
              if (radio) {
                onChange(option);
                return;
              }
              const checked = event.currentTarget.checked;
              onChange(options.filter((item) => (item === option ? checked : selected.includes(item))));
            }}
          />
          {option}
        </label>
      ))}
      {field.help && <small className="muted">{field.help}</small>}
    </fieldset>
  );
}
