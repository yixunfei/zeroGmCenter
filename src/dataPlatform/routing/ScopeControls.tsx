import {
  DIMENSION_LABELS,
  type Context,
  type Dimension,
  type ScopeOptions,
  type ScopePolicy,
  type Selector,
} from '../types';
import { InputField } from '../components/Primitives';

const dimensions = Object.keys(DIMENSION_LABELS) as Dimension[];
export function ScopeEditor({
  value,
  options,
  onChange,
}: {
  value: ScopePolicy;
  options: ScopeOptions;
  onChange: (value: ScopePolicy) => void;
}) {
  const change = (dimension: Dimension, selector: Selector) =>
    onChange({ selectors: { ...value.selectors, [dimension]: selector } });
  return (
    <fieldset className="dp-filter-editor">
      <legend>适用范围</legend>
      <p className="dp-help">各维度独立选择。“业务不使用”只匹配未指定该维度的请求。</p>
      <div className="dp-scope-grid">
        {dimensions.map((dimension) => (
          <div key={dimension}>
            <InputField label={DIMENSION_LABELS[dimension]}>
              <select
                value={value.selectors[dimension].mode}
                onChange={(event) => change(dimension, { mode: event.target.value as Selector['mode'], value: null })}
              >
                <option value="ANY">任意适用范围</option>
                <option value="EXACT">指定{DIMENSION_LABELS[dimension]}</option>
                <option value="UNSCOPED">业务不使用此维度</option>
              </select>
            </InputField>
            {value.selectors[dimension].mode === 'EXACT' && (
              <select
                required
                aria-label={`指定${DIMENSION_LABELS[dimension]}`}
                value={value.selectors[dimension].value || ''}
                onChange={(event) => change(dimension, { mode: 'EXACT', value: event.target.value })}
              >
                <option value="">请选择</option>
                {options[dimension].map((item) => (
                  <option key={item.value} value={item.value}>
                    {item.label}
                  </option>
                ))}
              </select>
            )}
          </div>
        ))}
      </div>
    </fieldset>
  );
}

export function ContextSelector({
  value,
  options,
  onChange,
}: {
  value: Context;
  options: ScopeOptions;
  onChange: (value: Context) => void;
}) {
  const selected: Record<Dimension, string> = {
    ENVIRONMENT: value.environmentId?.toString() || '',
    ZONE: value.zoneId?.toString() || '',
    REGION: value.regionKey || '',
    CHANNEL: value.channelKey || '',
  };
  const change = (dimension: Dimension, next: string) => {
    const patch =
      dimension === 'ENVIRONMENT'
        ? { environmentId: Number(next) || null, zoneId: null }
        : dimension === 'ZONE'
          ? { zoneId: Number(next) || null }
          : dimension === 'REGION'
            ? { regionKey: next || null }
            : { channelKey: next || null };
    onChange({ ...value, ...patch });
  };
  return (
    <div className="dp-scope-grid">
      {dimensions.map((dimension) => (
        <InputField key={dimension} label={`${DIMENSION_LABELS[dimension]}选择`}>
          <select value={selected[dimension]} onChange={(event) => change(dimension, event.target.value)}>
            <option value="">未指定</option>
            {options[dimension].map((item) => (
              <option key={item.value} value={item.value}>
                {item.label}
              </option>
            ))}
          </select>
        </InputField>
      ))}
    </div>
  );
}

export function scopeSummary(scope: ScopePolicy, options: ScopeOptions) {
  return dimensions
    .map((dimension) => {
      const selector = scope.selectors[dimension];
      const label =
        selector.mode === 'ANY'
          ? '任意'
          : selector.mode === 'UNSCOPED'
            ? '不使用'
            : options[dimension].find((item) => item.value === selector.value)?.label || selector.value;
      return `${DIMENSION_LABELS[dimension]}：${label}`;
    })
    .join(' · ');
}
