import { useCallback, useState } from 'react';
import { useScope } from '../scope';
import { questionCatalog } from '../dataPlatform/questions/api';
import { metricLabelOf } from '../dataPlatform/questions/resultViews';
import { StatusMessage } from '../dataPlatform/components/Primitives';
import { useRemote } from '../dataPlatform/useRemote';
import type { Question } from '../dataPlatform/questions/types';
import type { PageChartConfig, PageColumn, PageComponent } from '../pageSchema';
import { PageQueryFilterEditor } from './PageQueryFilterEditor';
import { outlineDefaults, outlineKeys, type PageOutlineConfig } from '../pageOutline';

function queryColumns(query: Question): PageColumn[] {
  const { aggregation, fields } = query.definition;
  if (!aggregation) return fields.map((key) => ({ key, label: key }));
  return [
    ...aggregation.groups.map((key) => ({ key, label: key })),
    ...aggregation.metrics.map((_, index) => {
      const key = `__gm_metric_${index}`;
      return {
        key,
        label: metricLabelOf({ name: key, type: 'DECIMAL', nullable: true }, aggregation),
        format: 'number',
      };
    }),
  ];
}

export function PageQueryBinding({
  component,
  components,
  onChange,
}: {
  component: PageComponent;
  components: PageComponent[];
  onChange: (component: PageComponent) => void;
}) {
  const { gameId } = useScope();
  if (gameId === undefined) return <p className="muted">在工作台选择游戏后，从该游戏的查询库添加数据。</p>;
  return <QueryPicker key={gameId} gameId={gameId} component={component} components={components} onChange={onChange} />;
}

function QueryPicker({
  gameId,
  component,
  components,
  onChange,
}: {
  gameId: number;
  component: PageComponent;
  components: PageComponent[];
  onChange: (component: PageComponent) => void;
}) {
  const [search, setSearch] = useState('');
  const [page, setPage] = useState(0);
  const catalog = useRemote(useCallback(() => questionCatalog(gameId, search, page), [gameId, search, page]));
  const options = (catalog.value?.items ?? []).filter(({ definition }) => {
    if (component.type === 'stats') return !!definition.aggregation && !definition.aggregation.groups.length;
    if (component.type === 'chart')
      return !!definition.aggregation?.groups.length && !!definition.aggregation.metrics.length;
    return true;
  });
  const source = component.dataSource;
  const singleField = component.type === 'record' && component.recordMode !== 'details';
  const query = options.find(({ id, version }) => id === source?.id && version === source.version);
  const columns = query ? queryColumns(query) : (component.columns ?? []);
  const optionValue = (id?: number, version?: number) => (id === undefined ? '' : `${id}:${version}`);
  const selection = optionValue(source?.id, source?.version);

  function pick(value: string) {
    const next = options.find(({ id, version }) => optionValue(id, version) === value);
    if (!next) return;
    const all = queryColumns(next);
    const chart =
      component.type === 'chart' && next.definition.aggregation
        ? ({
            mode: component.chart?.mode ?? 'bar',
            group: next.definition.aggregation.groups[0],
            metric: '__gm_metric_0',
          } as const)
        : undefined;
    const outline =
      component.type === 'outline'
        ? outlineDefaults(
            component.outline?.mode ?? 'timeline',
            all.map(({ key }) => key),
          )
        : undefined;
    const mapped = outline && outlineKeys(outline);
    onChange({
      ...component,
      dataSource: { type: 'query', id: next.id, version: next.version, queryName: next.name },
      dataPath: undefined,
      columns: chart
        ? all.filter(({ key }) => key === chart.group || key === chart.metric)
        : mapped
          ? all.filter(({ key }) => mapped.has(key))
          : all.slice(0, singleField ? 1 : 30),
      chart,
      outline,
      outputColumns: undefined,
      outputSelection: undefined,
      refreshable: true,
    });
  }

  function setOutline(outline: PageOutlineConfig) {
    const selected = outlineKeys(outline);
    onChange({ ...component, outline, columns: columns.filter(({ key }) => selected.has(key)) });
  }

  function setChart(patch: Partial<PageChartConfig>) {
    if (!component.chart) return;
    const chart = { ...component.chart, ...patch };
    onChange({
      ...component,
      chart,
      columns: columns.filter(({ key }) => key === chart.group || key === chart.metric),
    });
  }

  function toggleField(column: PageColumn, checked: boolean) {
    const selected = component.columns ?? [];
    const output = component.outputColumns?.filter((key) => checked || key !== column.key);
    onChange({
      ...component,
      columns: checked ? [...selected, column] : selected.filter(({ key }) => key !== column.key),
      outputColumns: output?.length ? output : undefined,
      outputSelection: output?.length ? component.outputSelection : undefined,
    });
  }

  return (
    <div className="nested-editor">
      <label>
        搜索保存的查询
        <input
          type="search"
          value={search}
          maxLength={160}
          onChange={(event) => {
            setPage(0);
            setSearch(event.target.value);
          }}
        />
      </label>
      <label>
        保存的查询
        <select
          aria-label="保存的查询"
          value={selection}
          onChange={(event) => pick(event.target.value)}
          disabled={catalog.busy}
        >
          <option value="" disabled>
            请选择
          </option>
          {selection && !query && (
            <option value={selection}>
              {source?.queryName || `查询 #${source?.id}`} · 版本 {source?.version}
            </option>
          )}
          {options.map(({ id, version, name }) => (
            <option key={id} value={optionValue(id, version)}>
              {name} · 版本 {version}
            </option>
          ))}
        </select>
      </label>
      <StatusMessage busy={catalog.busy} error={catalog.error} retry={catalog.refresh} />
      {(page > 0 || catalog.value?.hasMore) && (
        <div className="toolbar">
          <button
            type="button"
            className="outline"
            disabled={catalog.busy || page === 0}
            onClick={() => setPage(page - 1)}
          >
            上一页
          </button>
          <button
            type="button"
            className="outline"
            disabled={catalog.busy || !catalog.value?.hasMore}
            onClick={() => setPage(page + 1)}
          >
            下一页
          </button>
        </div>
      )}
      {component.type === 'chart' && component.chart && (
        <fieldset className="nested-editor">
          <legend>图表</legend>
          <label>
            图表类型
            <select
              aria-label="图表类型"
              value={component.chart.mode}
              onChange={(event) => setChart({ mode: event.target.value as PageChartConfig['mode'] })}
            >
              <option value="bar">柱状图</option>
              <option value="line">折线图</option>
              <option value="pie">饼图</option>
            </select>
          </label>
          {(['group', 'metric'] as const).map((axis) => (
            <label key={axis}>
              {axis === 'group' ? '图表分组' : '图表指标'}
              <select
                aria-label={axis === 'group' ? '图表分组' : '图表指标'}
                value={component.chart?.[axis]}
                disabled={!query}
                onChange={(event) => setChart({ [axis]: event.target.value })}
              >
                {columns
                  .filter(({ key }) => key.startsWith('__gm_metric_') === (axis === 'metric'))
                  .map(({ key, label }) => (
                    <option key={key} value={key}>
                      {label}
                    </option>
                  ))}
              </select>
            </label>
          ))}
        </fieldset>
      )}
      {component.type === 'outline' && component.outline && !!selection && (
        <OutlineFields value={component.outline} columns={columns} disabled={!query} onChange={setOutline} />
      )}
      {component.type !== 'chart' && component.type !== 'outline' && columns.length > 0 && (
        <fieldset>
          <legend>{singleField ? '选择一个显示字段' : '显示字段'}</legend>
          {columns.map((column) => {
            const checked = !!component.columns?.some(({ key }) => key === column.key);
            return (
              <label key={column.key} className="checkbox-label">
                <input
                  type={singleField ? 'radio' : 'checkbox'}
                  name={singleField ? `record-field-${component.id}` : undefined}
                  checked={checked}
                  disabled={!query || (!singleField && !checked && (component.columns?.length ?? 0) >= 30)}
                  onChange={(event) =>
                    singleField
                      ? onChange({ ...component, columns: [column] })
                      : toggleField(column, event.target.checked)
                  }
                />
                {column.label}
              </label>
            );
          })}
        </fieldset>
      )}
      {source && selection && (
        <>
          {component.type === 'table' && !!component.columns?.length && (
            <fieldset>
              <legend>行选择输出</legend>
              {!!component.outputColumns?.length && (
                <label>
                  选择方式
                  <select
                    aria-label="行选择方式"
                    value={component.outputSelection ?? 'single'}
                    onChange={(event) =>
                      onChange({
                        ...component,
                        outputSelection: event.target.value === 'multiple' ? 'multiple' : undefined,
                      })
                    }
                  >
                    <option value="single">单行</option>
                    <option value="multiple">多行</option>
                  </select>
                </label>
              )}
              {component.columns.map(({ key, label }) => (
                <label key={key} className="checkbox-label">
                  <input
                    type="checkbox"
                    checked={!!component.outputColumns?.includes(key)}
                    onChange={(event) => {
                      const next = (component.outputColumns ?? []).filter((current) => current !== key);
                      if (event.target.checked) next.push(key);
                      onChange({
                        ...component,
                        outputColumns: next.length ? next : undefined,
                        outputSelection: next.length ? component.outputSelection : undefined,
                      });
                    }}
                  />
                  输出 {label || key}
                </label>
              ))}
            </fieldset>
          )}
          <PageQueryFilterEditor
            query={query}
            bindings={source.queryFilters}
            outputs={components.filter(
              (item) => item.id !== component.id && item.outputColumns?.length && item.outputSelection !== 'multiple',
            )}
            onChange={(queryFilters) => {
              onChange({ ...component, dataSource: { ...source, queryFilters } });
            }}
          />
        </>
      )}
    </div>
  );
}

function OutlineFields({
  value,
  columns,
  disabled,
  onChange,
}: {
  value: PageOutlineConfig;
  columns: PageColumn[];
  disabled: boolean;
  onChange: (value: PageOutlineConfig) => void;
}) {
  const axes = [
    { field: 'label', title: '显示名称字段', selected: value.label },
    ...(value.mode === 'timeline'
      ? [{ field: 'time', title: '时间字段', selected: value.time }]
      : [
          { field: 'id', title: '节点标识字段', selected: value.id },
          { field: 'parent', title: '父节点字段', selected: value.parent },
        ]),
  ];
  return (
    <fieldset className="nested-editor">
      <legend>查询结果组织</legend>
      <label>
        结果组织方式
        <select
          aria-label="结果组织方式"
          value={value.mode}
          disabled={disabled}
          onChange={(event) =>
            onChange(
              outlineDefaults(
                event.target.value as PageOutlineConfig['mode'],
                columns.map(({ key }) => key),
              ),
            )
          }
        >
          <option value="timeline">时间线</option>
          <option value="tree">父子树</option>
        </select>
      </label>
      {axes.map(({ field, title, selected }) => (
        <label key={field}>
          {title}
          <select
            aria-label={title}
            disabled={disabled}
            value={selected}
            onChange={(event) => onChange({ ...value, [field]: event.target.value })}
          >
            {!selected && <option value="">请选择</option>}
            {columns.map(({ key, label }) => (
              <option key={key} value={key}>
                {label}
              </option>
            ))}
          </select>
        </label>
      ))}
    </fieldset>
  );
}
