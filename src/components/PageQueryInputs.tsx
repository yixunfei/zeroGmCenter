import { useState } from 'react';

export function PageQueryInputs({
  title,
  fields,
  onApply,
  onReset,
}: {
  title: string;
  fields: string[];
  onApply: (values: Record<string, string>) => void;
  onReset: () => void;
}) {
  const [values, setValues] = useState<Record<string, string>>({});
  const label = `${title}查询参数`;
  return (
    <form
      className="panel config-form"
      aria-label={label}
      onSubmit={(event) => {
        event.preventDefault();
        onApply(Object.fromEntries(fields.map((field) => [field, values[field]])));
      }}
    >
      <div className="inline-fields">
        {fields.map((field) => (
          <label key={field}>
            {field}
            <input
              required
              maxLength={2000}
              value={Object.prototype.hasOwnProperty.call(values, field) ? values[field] : ''}
              onChange={(event) => setValues((current) => ({ ...current, [field]: event.target.value }))}
            />
          </label>
        ))}
      </div>
      <div className="toolbar">
        <button type="submit" className="primary">
          查询
        </button>
        <button
          type="button"
          className="outline"
          onClick={() => {
            setValues({});
            onReset();
          }}
        >
          重置
        </button>
      </div>
    </form>
  );
}
