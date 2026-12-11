import { ArrowDown, ArrowUp, Plus, X } from 'lucide-react';
import type { DataField, PreviewRequest, Sort } from '../types';
import { FilterEditor } from '../components/FilterEditor';
import { InputField } from '../components/Primitives';
import { AggregationEditor } from './AggregationEditor';
import { ConditionGroupsEditor } from './ConditionGroupsEditor';
import { groupFilters, MAX_FILTERS } from '../components/filterGroups';

export function moveItem<T>(items: T[], index: number, delta: number) {
  const next = [...items],
    destination = index + delta;
  if (destination < 0 || destination >= next.length) return items;
  [next[index], next[destination]] = [next[destination], next[index]];
  return next;
}
export function QueryFieldsEditor({
  datasetId,
  fields,
  value,
  onChange,
}: {
  datasetId: number;
  fields: DataField[];
  value: PreviewRequest;
  onChange: (value: PreviewRequest) => void;
}) {
  const resultFields = fields.filter((field) => !field.filterOnly);
  const configured = [
    ...value.fields,
    ...value.filters.map((filter) => filter.field),
    ...groupFilters(value.filterGroup).map((filter) => filter.field),
    ...value.sort.map((item) => item.field),
    ...(value.aggregation?.groups ?? []),
    ...(value.aggregation?.metrics.flatMap((metric) => (metric.field ? [metric.field] : [])) ?? []),
  ];
  const absent = [...new Set(configured)].filter((name) => !fields.some((field) => field.name === name));
  return (
    <div className="dq-editor-fields">
      {!!absent.length && (
        <p className="dp-message dp-error" role="alert">
          当前不可用字段 {absent.join('、')}。请检查各字段的配置后重新运行。
        </p>
      )}
      <InputField label="查询方式">
        <select
          value={value.aggregation ? 'summary' : 'detail'}
          onChange={(event) =>
            onChange({
              ...value,
              sort: [],
              aggregation:
                event.target.value === 'summary'
                  ? { groups: [], metrics: [{ operation: 'COUNT_ROWS', field: null }] }
                  : null,
            })
          }
        >
          <option value="detail">明细记录</option>
          <option value="summary">分组统计</option>
        </select>
      </InputField>
      {value.aggregation ? (
        <AggregationEditor
          datasetId={datasetId}
          context={value.context}
          fields={resultFields}
          value={value.aggregation}
          onChange={(aggregation) => onChange({ ...value, aggregation })}
        />
      ) : (
        <FieldSelection
          fields={resultFields}
          selected={value.fields}
          onChange={(selected) => onChange({ ...value, fields: selected })}
        />
      )}
      <FilterEditor
        allowRelativeTime
        fields={fields}
        value={value.filters}
        onChange={(filters) => onChange({ ...value, filters })}
        maxConditions={Math.min(10, MAX_FILTERS - groupFilters(value.filterGroup).length)}
      />
      <ConditionGroupsEditor
        fields={fields}
        value={value.filterGroup}
        flatCount={value.filters.length}
        onChange={(filterGroup) => onChange({ ...value, filterGroup })}
      />
      {!value.aggregation && (
        <SortEditor fields={resultFields} value={value.sort} onChange={(sort) => onChange({ ...value, sort })} />
      )}
      <InputField label="每页行数" hint="预览读取一页；连续读取可翻页。完整导出请保存查询后创建导出任务。">
        <select value={value.limit} onChange={(event) => onChange({ ...value, limit: Number(event.target.value) })}>
          {[20, 50, 100, 200].map((limit) => (
            <option key={limit} value={limit}>
              {limit} 行
            </option>
          ))}
        </select>
      </InputField>
    </div>
  );
}
function FieldSelection({
  fields,
  selected,
  onChange,
}: {
  fields: DataField[];
  selected: string[];
  onChange: (fields: string[]) => void;
}) {
  return (
    <fieldset className="dq-field-selection">
      <legend>结果字段与顺序</legend>
      <div className="dp-field-chips">
        {fields.map((field) => (
          <label key={field.name}>
            <input
              type="checkbox"
              checked={selected.includes(field.name)}
              onChange={(event) =>
                onChange(
                  event.target.checked ? [...selected, field.name] : selected.filter((name) => name !== field.name),
                )
              }
            />
            <span>
              {field.name}
              <small>{field.type}</small>
            </span>
          </label>
        ))}
      </div>
      <ol className="dq-field-order">
        {selected.map((name, index) => (
          <li key={name}>
            <span>
              {index + 1}. {name}
            </span>
            <button
              type="button"
              disabled={index === 0}
              aria-label={`前移字段 ${name}`}
              onClick={() => onChange(moveItem(selected, index, -1))}
            >
              <ArrowUp size={14} />
            </button>
            <button
              type="button"
              disabled={index === selected.length - 1}
              aria-label={`后移字段 ${name}`}
              onClick={() => onChange(moveItem(selected, index, 1))}
            >
              <ArrowDown size={14} />
            </button>
          </li>
        ))}
      </ol>
    </fieldset>
  );
}
function SortEditor({
  fields,
  value,
  onChange,
}: {
  fields: DataField[];
  value: Sort[];
  onChange: (value: Sort[]) => void;
}) {
  const candidates = fields.filter((field) => !['OBJECT', 'ARRAY', 'UNKNOWN'].includes(field.type));
  const available = candidates.filter((field) => !value.some((item) => item.field === field.name));
  const patch = (index: number, change: Partial<Sort>) =>
    onChange(value.map((item, i) => (i === index ? { ...item, ...change } : item)));
  return (
    <fieldset className="dp-filter-editor">
      <legend>排序优先级</legend>
      <p className="dp-help">从上到下依次排序；相同值的记录没有唯一顺序保证。</p>
      {value.map((sort, index) => (
        <div className="dq-sort-row" key={index}>
          <select
            aria-label={`排序字段 ${index + 1}`}
            value={sort.field}
            onChange={(event) => patch(index, { field: event.target.value })}
          >
            {candidates
              .filter((field) => field.name === sort.field || available.includes(field))
              .map((field) => (
                <option key={field.name}>{field.name}</option>
              ))}
          </select>
          <select
            aria-label={`排序方向 ${index + 1}`}
            value={String(sort.descending)}
            onChange={(event) => patch(index, { descending: event.target.value === 'true' })}
          >
            <option value="false">升序</option>
            <option value="true">降序</option>
          </select>
          <button
            type="button"
            disabled={index === 0}
            aria-label={`提高排序优先级 ${index + 1}`}
            onClick={() => onChange(moveItem(value, index, -1))}
          >
            <ArrowUp size={15} />
          </button>
          <button
            type="button"
            aria-label={`移除排序 ${index + 1}`}
            onClick={() => onChange(value.filter((_, i) => i !== index))}
          >
            <X size={15} />
          </button>
        </div>
      ))}
      <button
        type="button"
        disabled={value.length >= 5 || !available.length}
        onClick={() => onChange([...value, { field: available[0].name, descending: false }])}
      >
        <Plus size={14} />
        添加排序
      </button>
    </fieldset>
  );
}
