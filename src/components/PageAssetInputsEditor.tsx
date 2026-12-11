import { pageAssetInputKey, type PageAssetInputOption, type PageAssetInputValue } from '../pageAssetInputs';
import type { PageAssetInput } from '../pageSchema';

export function PageAssetInputsEditor({
  options,
  inputs,
  onChange,
}: {
  options: PageAssetInputOption[];
  inputs: PageAssetInput[];
  onChange: (next: PageAssetInput[]) => void;
}) {
  if (!options.length) return null;
  return (
    <fieldset className="nested-editor">
      <legend>模板输入参数</legend>
      {options.map(({ componentId, field, label }) => {
        const key = pageAssetInputKey({ componentId, field });
        const input = inputs.find((item) => pageAssetInputKey(item) === key);
        return (
          <div key={key}>
            <label className="checkbox-label">
              <input
                type="checkbox"
                checked={!!input}
                disabled={!input && inputs.length >= 10}
                onChange={(event) =>
                  onChange(
                    event.target.checked
                      ? [...inputs, { componentId, field, label: label.slice(0, 200) }]
                      : inputs.filter((item) => pageAssetInputKey(item) !== key),
                  )
                }
              />
              {label}
            </label>
            {input && (
              <label>
                参数名称
                <input
                  aria-label={`${label} 参数名称`}
                  value={input.label}
                  maxLength={200}
                  onChange={(event) =>
                    onChange(
                      inputs.map((item) =>
                        pageAssetInputKey(item) === key ? { ...item, label: event.target.value } : item,
                      ),
                    )
                  }
                />
              </label>
            )}
          </div>
        );
      })}
    </fieldset>
  );
}

export function PageAssetInputValues({
  inputs,
  values,
  onChange,
}: {
  inputs: PageAssetInputOption[];
  values: Record<string, PageAssetInputValue>;
  onChange: (next: Record<string, PageAssetInputValue>) => void;
}) {
  if (!inputs.length) return null;
  return (
    <fieldset className="nested-editor">
      <legend>填写模板输入</legend>
      {inputs.map((input) => {
        const key = pageAssetInputKey(input);
        const value = values[key] ?? input.value;
        const update = (next: PageAssetInputValue) => onChange({ ...values, [key]: next });
        return (
          <label key={key}>
            {input.label}
            {typeof input.value === 'boolean' ? (
              <select value={String(value)} onChange={(event) => update(event.target.value === 'true')}>
                <option value="false">否</option>
                <option value="true">是</option>
              </select>
            ) : (
              <input
                type={typeof input.value === 'number' ? 'number' : 'text'}
                step="any"
                maxLength={2000}
                value={String(value)}
                onChange={(event) =>
                  update(
                    typeof input.value === 'number' && event.target.value !== ''
                      ? Number(event.target.value)
                      : event.target.value,
                  )
                }
              />
            )}
          </label>
        );
      })}
    </fieldset>
  );
}
