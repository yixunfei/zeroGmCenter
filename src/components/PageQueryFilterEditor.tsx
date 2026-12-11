import type { ConditionGroup, Filter } from '../dataPlatform/types';
import type { Question } from '../dataPlatform/questions/types';
import type { PageComponent, PageQueryFilterBinding } from '../pageSchema';
import { PageParameterValue } from './PageParameterBindingsEditor';
import { PageOutputField } from './PageOutputField';

const scalarOperators = new Set<Filter['operator']>(['EQ', 'NE', 'GT', 'GTE', 'LT', 'LTE']);
const sources: Record<PageQueryFilterBinding['source'], string> = {
  input: '组件筛选输入',
  static: '固定值',
  url: '网址查询参数',
  scope: '页面范围',
  output: '其他组件的行选择',
};

function groupFields(group?: ConditionGroup | null): string[] {
  if (!group) return [];
  return [...(group.filters ?? []).map(({ field }) => field), ...(group.groups ?? []).flatMap(groupFields)];
}

export function PageQueryFilterEditor({
  query,
  bindings,
  outputs,
  onChange,
}: {
  query?: Question;
  bindings?: Record<string, PageQueryFilterBinding>;
  outputs: PageComponent[];
  onChange: (next?: Record<string, PageQueryFilterBinding>) => void;
}) {
  const filters = query?.definition.filters ?? [];
  const names = [...filters.map(({ field }) => field), ...groupFields(query?.definition.filterGroup)];
  const available = new Map(
    filters
      .filter(
        ({ field, operator }) => scalarOperators.has(operator) && names.filter((name) => name === field).length === 1,
      )
      .map((filter) => [filter.field, filter]),
  );
  const keys = [...new Set([...available.keys(), ...Object.keys(bindings ?? {})])];
  if (!keys.length) return null;

  function update(key: string, next?: PageQueryFilterBinding) {
    const entries = Object.entries(bindings ?? {}).filter(([field]) => field !== key);
    if (next) entries.push([key, next]);
    onChange(entries.length ? Object.fromEntries(entries) : undefined);
  }

  return (
    <fieldset className="nested-editor">
      <legend>查询参数来源</legend>
      {keys.map((key) => {
        const binding = Object.prototype.hasOwnProperty.call(bindings ?? {}, key) ? bindings?.[key] : undefined;
        const filter = available.get(key);
        const label = `${key} 查询参数`;
        return (
          <div className="field-card" key={key}>
            <label>
              {key}
              {filter && ` · ${filter.operator}`}
              <select
                aria-label={`${label}来源`}
                value={binding?.source ?? ''}
                onChange={(event) => {
                  const source = event.target.value as PageQueryFilterBinding['source'] | '';
                  update(
                    key,
                    source
                      ? {
                          source,
                          key:
                            source === 'scope'
                              ? 'gameId'
                              : source === 'output'
                                ? outputs[0]?.outputColumns?.[0]
                                : undefined,
                          componentId: source === 'output' ? outputs[0]?.id : undefined,
                          value: source === 'static' ? filter?.value : undefined,
                        }
                      : undefined,
                  );
                }}
              >
                <option value="">保存查询的值</option>
                {Object.entries(sources).map(([value, text]) => (
                  <option key={value} value={value} disabled={!filter || (value === 'output' && !outputs.length)}>
                    {text}
                  </option>
                ))}
              </select>
            </label>
            {binding?.source === 'output' && (
              <PageOutputField
                label={`${label}输出字段`}
                reference={binding}
                outputs={outputs}
                onChange={(reference) => update(key, { source: 'output', ...reference })}
              />
            )}
            {binding?.source === 'url' && (
              <input
                aria-label={`${label}网址键`}
                value={binding.key ?? ''}
                onChange={(event) => update(key, { ...binding, key: event.target.value })}
              />
            )}
            {binding?.source === 'scope' && (
              <select
                aria-label={`${label}范围字段`}
                value={binding.key ?? 'gameId'}
                onChange={(event) => update(key, { ...binding, key: event.target.value })}
              >
                <option value="gameId">当前游戏</option>
                <option value="environmentId">当前环境</option>
              </select>
            )}
            {binding?.source === 'static' && (
              <PageParameterValue
                value={binding.value}
                label={label}
                onChange={(value) => update(key, { ...binding, value })}
              />
            )}
          </div>
        );
      })}
    </fieldset>
  );
}
