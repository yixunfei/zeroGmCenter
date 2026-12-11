import { useCallback } from 'react';
import { ArrowDown, ArrowUp, Plus, X } from 'lucide-react';
import { readableDatasetMetadata } from '../api';
import { StatusMessage } from '../components/Primitives';
import type { Aggregation, AggregateOperation, Context, DataField } from '../types';
import { useRemote } from '../useRemote';
import { TimeBucketEditor } from './TimeBucketEditor';
import { withTimeBucket } from './timeBuckets';
import { AGGREGATE_OPERATION_LABELS } from './resultViews';
type Props = {
  datasetId: number;
  context: Context;
  fields: DataField[];
  value: Aggregation;
  onChange: (value: Aggregation) => void;
};
export function AggregationEditor({ datasetId, context, fields, value, onChange }: Props) {
  const capabilities = useRemote(useCallback(() => readableDatasetMetadata(datasetId, context), [datasetId, context]));
  const scalar = fields.filter((field) => !field.filterOnly && !['ARRAY', 'OBJECT', 'UNKNOWN'].includes(field.type));
  const eligible = capabilities.value
    ? new Set(capabilities.value.fields.filter((field) => field.groupable).map((field) => field.name))
    : null;
  const candidates = scalar.filter((field) => !eligible || eligible.has(field.name));
  const timestamps = value.groups.filter((name) =>
    scalar.some((field) => field.name === name && field.type === 'DATETIME'),
  );
  const reorder = (index: number, step: number) => {
    const groups = [...value.groups];
    [groups[index], groups[index + step]] = [groups[index + step], groups[index]];
    onChange({ ...value, groups });
  };
  return (
    <fieldset className="dp-filter-editor">
      <legend>分组与指标</legend>
      <p className="dp-help">按全部匹配记录计算指标。分组依次升序返回，最多选择 3 个分组和 8 个指标。</p>
      <StatusMessage error={capabilities.error} retry={capabilities.refresh} />
      {capabilities.value && !capabilities.value.aggregate && <p role="status">当前范围没有支持统计的可用路由。</p>}
      <div className="dp-field-chips">
        {candidates.map((field) => (
          <label key={field.name}>
            <input
              type="checkbox"
              checked={value.groups.includes(field.name)}
              disabled={value.groups.length >= 3 && !value.groups.includes(field.name)}
              onChange={(event) =>
                onChange(
                  event.target.checked
                    ? { ...value, groups: [...value.groups, field.name] }
                    : withTimeBucket(
                        { ...value, groups: value.groups.filter((name) => name !== field.name) },
                        field.name,
                      ),
                )
              }
            />
            分组：{field.name}
          </label>
        ))}
      </div>
      {!!value.groups.length && (
        <ol className="dq-field-order" aria-label="分组顺序">
          {value.groups.map((name, index) => (
            <li key={name}>
              <span>
                {name}
                {candidates.some((field) => field.name === name) ? '' : '（当前不可用）'}
              </span>
              <button
                type="button"
                disabled={index === 0}
                aria-label={`前移分组 ${name}`}
                onClick={() => reorder(index, -1)}
              >
                <ArrowUp size={14} />
              </button>
              <button
                type="button"
                disabled={index === value.groups.length - 1}
                aria-label={`后移分组 ${name}`}
                onClick={() => reorder(index, 1)}
              >
                <ArrowDown size={14} />
              </button>
              {!candidates.some((field) => field.name === name) && (
                <button
                  type="button"
                  aria-label={`移除分组 ${name}`}
                  onClick={() =>
                    onChange(withTimeBucket({ ...value, groups: value.groups.filter((group) => group !== name) }, name))
                  }
                >
                  <X size={14} />
                </button>
              )}
            </li>
          ))}
        </ol>
      )}
      {timestamps.length > 0 && (
        <TimeBucketEditor
          key={JSON.stringify([datasetId, context, timestamps[0]])}
          datasetId={datasetId}
          context={context}
          fields={timestamps}
          value={value}
          onChange={onChange}
        />
      )}
      {value.metrics.map((metric, index) => (
        <MetricEditor
          key={index}
          index={index}
          metric={metric}
          fields={candidates}
          exactDistinct={capabilities.value?.exactDistinct !== false}
          onChange={(updated) =>
            onChange({ ...value, metrics: value.metrics.map((item, i) => (i === index ? updated : item)) })
          }
          remove={
            value.metrics.length > 1
              ? () => onChange({ ...value, metrics: value.metrics.filter((_, i) => i !== index) })
              : undefined
          }
        />
      ))}
      <button
        type="button"
        disabled={value.metrics.length >= 8 || capabilities.value?.aggregate === false}
        onClick={() => onChange({ ...value, metrics: [...value.metrics, { operation: 'COUNT_ROWS', field: null }] })}
      >
        <Plus size={14} />
        添加指标
      </button>
    </fieldset>
  );
}
function MetricEditor({
  index,
  metric,
  fields,
  exactDistinct,
  onChange,
  remove,
}: {
  index: number;
  metric: Aggregation['metrics'][number];
  fields: DataField[];
  exactDistinct: boolean;
  onChange: (metric: Aggregation['metrics'][number]) => void;
  remove?: () => void;
}) {
  const candidates = (operation: AggregateOperation) =>
    fields.filter(
      (field) =>
        operation === 'COUNT_DISTINCT' || operation === 'COUNT_NON_NULL' || ['INTEGER', 'DECIMAL'].includes(field.type),
    );
  return (
    <div className="dq-sort-row">
      <select
        aria-label={`指标类型 ${index + 1}`}
        value={metric.operation}
        onChange={(event) => {
          const operation = event.target.value as AggregateOperation;
          onChange({
            operation,
            field:
              operation === 'COUNT_ROWS'
                ? null
                : candidates(operation).find((field) => field.name === metric.field)?.name ||
                  candidates(operation)[0]?.name ||
                  '',
          });
        }}
      >
        {Object.entries(AGGREGATE_OPERATION_LABELS).map(([key, label]) => (
          <option
            key={key}
            value={key}
            disabled={
              (key === 'COUNT_DISTINCT' && !exactDistinct) ||
              (key !== 'COUNT_ROWS' && !candidates(key as AggregateOperation).length)
            }
          >
            {label}
          </option>
        ))}
      </select>
      {metric.operation !== 'COUNT_ROWS' && (
        <select
          aria-label={`指标字段 ${index + 1}`}
          value={metric.field || ''}
          onChange={(event) => onChange({ ...metric, field: event.target.value })}
        >
          <option value="" disabled>
            选择字段
          </option>
          {metric.field && !candidates(metric.operation).some((field) => field.name === metric.field) && (
            <option value={metric.field} disabled>
              {metric.field}（当前不可用）
            </option>
          )}
          {candidates(metric.operation).map((field) => (
            <option key={field.name}>{field.name}</option>
          ))}
        </select>
      )}
      <button type="button" disabled={!remove} aria-label={`移除指标 ${index + 1}`} onClick={remove}>
        <X size={15} />
      </button>
    </div>
  );
}
