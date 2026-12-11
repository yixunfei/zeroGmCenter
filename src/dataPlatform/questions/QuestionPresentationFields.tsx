import { InputField } from '../components/Primitives';
import type { Aggregation, PreviewRequest } from '../types';
import { AGGREGATE_OPERATION_LABELS as metricOperations, RESULT_VIEW_LABELS } from './resultViews';
import { parameterFilters } from './questionParameters';
import type { MetricFormat, Question, QuestionPresentation, QuestionVisualization } from './types';

export type PresentationDraft = {
  metricSource?: Aggregation | null;
  metricLabels: Record<string, string>;
  runParameters: string[];
  title: string;
  metricFormats: Record<string, MetricFormat>;
  defaultView?: QuestionVisualization;
};

export function presentationDraft(source?: Question): PresentationDraft {
  return {
    metricSource: source?.definition.aggregation,
    metricLabels: source?.presentation?.metricLabels ?? {},
    runParameters: source?.presentation?.runParameters ?? [],
    title: source?.presentation?.title ?? '',
    metricFormats: source?.presentation?.metricFormats ?? {},
  };
}

export function buildPresentation(definition: PreviewRequest, draft: PresentationDraft): QuestionPresentation {
  const keys = new Set(parameterFilters(definition).map((filter) => filter.field));
  const aliases = (definition.aggregation?.metrics ?? []).flatMap((metric, index) => {
    const previous = draft.metricSource?.metrics[index];
    return previous?.operation === metric.operation && previous.field === metric.field ? [metricAlias(index)] : [];
  });
  const metricLabels = Object.fromEntries(
    aliases.filter((alias) => alias in draft.metricLabels).map((alias) => [alias, draft.metricLabels[alias]]),
  );
  const metricFormats = Object.fromEntries(
    aliases.filter((alias) => alias in draft.metricFormats).map((alias) => [alias, draft.metricFormats[alias]]),
  );
  return {
    runParameters: draft.runParameters.filter((key) => keys.has(key)),
    metricLabels,
    ...(draft.title.trim() ? { title: draft.title.trim() } : {}),
    ...(Object.keys(metricFormats).length ? { metricFormats } : {}),
  };
}

export function defaultVisualization(aggregation: Aggregation | null | undefined, current?: QuestionVisualization) {
  if (!current) return undefined;
  if (current.view === 'table') return { ...current, group: null, metric: null };
  if (!aggregation?.groups.length || !aggregation.metrics.length) return undefined;
  const aliases = aggregation.metrics.map((_, index) => metricAlias(index));
  return {
    ...current,
    group: current.group && aggregation.groups.includes(current.group) ? current.group : aggregation.groups[0],
    metric: current.metric && aliases.includes(current.metric) ? current.metric : aliases[0],
  };
}

function metricAlias(index: number) {
  return `__gm_metric_${index}`;
}

export function QuestionPresentationFields({
  definition,
  draft,
  onChange,
}: {
  definition: PreviewRequest;
  draft: PresentationDraft;
  onChange: (next: PresentationDraft) => void;
}) {
  const filters = parameterFilters(definition);
  const presentation = buildPresentation(definition, draft);
  const aggregation = definition.aggregation;
  return (
    <>
      {filters.length > 0 && (
        <fieldset className="dp-filter-editor">
          <legend>允许临时填写的运行参数</legend>
          <p className="dp-help">所选条件可在每次运行时填写新值。保存值、业务范围和排序仍随查询保留。</p>
          <div className="dp-field-chips">
            {filters.map((filter) => (
              <label key={filter.field}>
                <input
                  type="checkbox"
                  checked={presentation.runParameters.includes(filter.field)}
                  disabled={
                    presentation.runParameters.length >= 10 && !presentation.runParameters.includes(filter.field)
                  }
                  onChange={(event) =>
                    onChange({
                      ...draft,
                      runParameters: event.target.checked
                        ? [...presentation.runParameters, filter.field]
                        : presentation.runParameters.filter((name) => name !== filter.field),
                    })
                  }
                />
                {filter.field}
              </label>
            ))}
          </div>
        </fieldset>
      )}
      <InputField label="结果标题">
        <input
          maxLength={100}
          value={draft.title}
          onChange={(event) => onChange({ ...draft, title: event.target.value })}
        />
      </InputField>
      {aggregation && (
        <fieldset className="dp-filter-editor">
          <legend>自定义指标与视图</legend>
          <div className="dp-scope-grid">
            {aggregation.metrics.map((metric, index) => {
              const alias = metricAlias(index);
              const format = presentation.metricFormats?.[alias] ?? {};
              const setFormat = (next: MetricFormat) =>
                onChange({
                  ...draft,
                  metricSource: aggregation,
                  metricLabels: presentation.metricLabels,
                  metricFormats: { ...presentation.metricFormats, [alias]: next },
                });
              return (
                <div className="dp-form-grid" key={alias}>
                  <InputField
                    label={`指标显示名 ${index + 1}`}
                    hint={[metricOperations[metric.operation], metric.field].filter(Boolean).join(' ')}
                  >
                    <input
                      maxLength={80}
                      value={presentation.metricLabels[alias] ?? ''}
                      onChange={(event) =>
                        onChange({
                          ...draft,
                          metricSource: aggregation,
                          metricFormats: presentation.metricFormats ?? {},
                          metricLabels: { ...presentation.metricLabels, [alias]: event.target.value },
                        })
                      }
                    />
                  </InputField>
                  <InputField label={`指标单位 ${index + 1}`}>
                    <input
                      maxLength={24}
                      value={format.unit ?? ''}
                      onChange={(event) => setFormat({ ...format, unit: event.target.value })}
                    />
                  </InputField>
                  <InputField label={`指标小数位 ${index + 1}`}>
                    <select
                      value={format.fractionDigits ?? ''}
                      onChange={(event) =>
                        setFormat({
                          ...format,
                          fractionDigits: event.target.value === '' ? null : Number(event.target.value),
                        })
                      }
                    >
                      <option value="">原始精度</option>
                      {Array.from({ length: 9 }, (_, digits) => (
                        <option key={digits} value={digits}>
                          {digits} 位
                        </option>
                      ))}
                    </select>
                  </InputField>
                </div>
              );
            })}
          </div>
          {aggregation.groups.length > 0 && (
            <DefaultViewFields
              aggregation={aggregation}
              labels={presentation.metricLabels}
              view={defaultVisualization(aggregation, draft.defaultView)}
              onChange={(defaultView) => onChange({ ...draft, defaultView })}
            />
          )}
        </fieldset>
      )}
    </>
  );
}

function DefaultViewFields({
  aggregation,
  labels,
  view,
  onChange,
}: {
  aggregation: Aggregation;
  labels: Record<string, string>;
  view?: QuestionVisualization;
  onChange: (value?: QuestionVisualization) => void;
}) {
  return (
    <div className="dp-scope-grid">
      <InputField label="默认展示">
        <select
          value={view?.view ?? ''}
          onChange={(event) => {
            const mode = event.target.value as QuestionVisualization['view'] | '';
            onChange(mode ? { view: mode, group: view?.group ?? null, metric: view?.metric ?? null } : undefined);
          }}
        >
          <option value="">沿用个人视图</option>
          {Object.entries(RESULT_VIEW_LABELS).map(([key, label]) => (
            <option key={key} value={key}>
              {label}
            </option>
          ))}
        </select>
      </InputField>
      {view && view.view !== 'table' && (
        <>
          <InputField label="默认图表分组">
            <select value={view.group ?? ''} onChange={(event) => onChange({ ...view, group: event.target.value })}>
              {aggregation.groups.map((name) => (
                <option key={name}>{name}</option>
              ))}
            </select>
          </InputField>
          <InputField label="默认图表指标">
            <select value={view.metric ?? ''} onChange={(event) => onChange({ ...view, metric: event.target.value })}>
              {aggregation.metrics.map((metric, index) => (
                <option key={index} value={metricAlias(index)}>
                  {labels[metricAlias(index)] ||
                    [metricOperations[metric.operation], metric.field].filter(Boolean).join(' ')}
                </option>
              ))}
            </select>
          </InputField>
        </>
      )}
    </div>
  );
}
