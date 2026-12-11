import { Plus, Trash2 } from 'lucide-react';
import type { DataSourceRef, PageComponent, PageField, ParamBinding } from '../pageSchema';
import { PageOutputField } from './PageOutputField';

const scopeFields = { gameId: '当前游戏', environmentId: '当前环境' };
const sourceLabels = {
  static: '固定值',
  scope: '页面范围',
  url: '网址查询参数',
  field: '表单字段',
  output: '其他组件的行选择',
};

export function PageParameterValue({
  value,
  label,
  onChange,
}: {
  value: unknown;
  label: string;
  onChange: (value: unknown) => void;
}) {
  const type = typeof value === 'boolean' ? 'boolean' : typeof value === 'number' ? 'number' : 'text';
  return (
    <>
      <select
        aria-label={`${label}值类型`}
        value={type}
        onChange={(event) => {
          onChange(event.target.value === 'boolean' ? false : event.target.value === 'number' ? 0 : '');
        }}
      >
        <option value="text">文本</option>
        <option value="number">数字</option>
        <option value="boolean">布尔</option>
      </select>
      {type === 'boolean' ? (
        <select
          aria-label={`${label}值`}
          value={String(value)}
          onChange={(event) => onChange(event.target.value === 'true')}
        >
          <option value="false">否</option>
          <option value="true">是</option>
        </select>
      ) : (
        <input
          aria-label={`${label}值`}
          type={type}
          step="any"
          value={String(value ?? '')}
          onChange={(event) => {
            onChange(type === 'number' && event.target.value !== '' ? Number(event.target.value) : event.target.value);
          }}
        />
      )}
    </>
  );
}

export function PageParameterBindingsEditor({
  source,
  fields,
  outputs,
  onChange,
}: {
  source: DataSourceRef;
  fields?: PageField[];
  outputs?: PageComponent[];
  onChange: (patch: Partial<DataSourceRef>) => void;
}) {
  const params = Object.entries(source.params ?? {});
  const selectable = fields?.filter((field) => field.key) ?? [];
  const sources = Object.entries(sourceLabels).filter(
    ([type]) => (type !== 'field' || fields !== undefined) && (type !== 'output' || outputs !== undefined),
  );
  const replace = (entries: [string, ParamBinding][]) =>
    onChange({ params: entries.length ? Object.fromEntries(entries) : undefined });
  return (
    <fieldset className="nested-editor">
      <legend>请求参数</legend>
      {fields && (
        <label className="checkbox-label">
          <input
            type="checkbox"
            checked={source.formInputMode === 'bindings'}
            onChange={(event) => {
              onChange({ formInputMode: event.target.checked ? 'bindings' : undefined });
            }}
          />
          只提交已绑定的参数
        </label>
      )}
      {params.map(([name, binding], index) => {
        const label = `参数 ${index + 1}`;
        const update = (nextName: string, next: ParamBinding) => {
          if (nextName !== name && params.some(([current]) => current === nextName)) return;
          replace(params.map((entry, current) => (current === index ? [nextName, next] : entry)));
        };
        const options =
          binding.source === 'scope'
            ? Object.entries(scopeFields)
            : selectable.map(({ key, label }) => [key, label || key]);
        return (
          <div className="field-card" key={index}>
            <input
              aria-label={`${label}名称`}
              placeholder="接口参数名"
              value={name}
              onChange={(event) => update(event.target.value, binding)}
            />
            <select
              aria-label={`${label}来源`}
              value={binding.source}
              onChange={(event) => {
                const type = event.target.value as ParamBinding['source'];
                update(name, {
                  source: type,
                  key:
                    type === 'scope'
                      ? 'gameId'
                      : type === 'field'
                        ? selectable[0]?.key
                        : type === 'output'
                          ? outputs?.[0]?.outputColumns?.[0]
                          : undefined,
                  componentId: type === 'output' ? outputs?.[0]?.id : undefined,
                });
              }}
            >
              {sources.map(([type, title]) => (
                <option key={type} value={type} disabled={type === 'output' && !outputs?.length}>
                  {title}
                </option>
              ))}
            </select>
            {binding.source === 'static' ? (
              <PageParameterValue
                value={binding.value}
                label={label}
                onChange={(value) => update(name, { ...binding, value })}
              />
            ) : binding.source === 'output' ? (
              <PageOutputField
                label={`${label}输出字段`}
                reference={binding}
                outputs={outputs ?? []}
                onChange={(reference) => update(name, { source: 'output', ...reference })}
              />
            ) : binding.source === 'url' ? (
              <input
                aria-label={`${label}引用`}
                placeholder="网址查询参数名"
                value={binding.key ?? ''}
                onChange={(event) => update(name, { ...binding, key: event.target.value })}
              />
            ) : (
              <select
                aria-label={`${label}引用`}
                value={binding.key ?? ''}
                onChange={(event) => update(name, { ...binding, key: event.target.value })}
              >
                <option value="">请选择</option>
                {binding.key && !options.some(([key]) => key === binding.key) && (
                  <option value={binding.key}>{binding.key}（不可用）</option>
                )}
                {options.map(([key, title]) => (
                  <option key={key} value={key}>
                    {title}
                  </option>
                ))}
              </select>
            )}
            <button
              type="button"
              className="icon-btn danger-text"
              aria-label={`移除${label}`}
              onClick={() => replace(params.filter((_, current) => current !== index))}
            >
              <Trash2 size={14} />
            </button>
          </div>
        );
      })}
      <button
        type="button"
        className="outline"
        disabled={params.some(([name]) => !name.trim())}
        onClick={() => replace([...params, ['', { source: 'static' }]])}
      >
        <Plus size={14} />
        添加参数
      </button>
    </fieldset>
  );
}
