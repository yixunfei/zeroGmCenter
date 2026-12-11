import type { ReadResult } from '../dataPlatform/types';
import type { PageComponent } from '../pageSchema';

function valueAt(row: Record<string, unknown>, key: string) {
  return Object.prototype.hasOwnProperty.call(row, key) ? row[key] : undefined;
}

function displayValue(value: unknown) {
  if (value === null || value === undefined || value === '') return '—';
  return typeof value === 'object' ? JSON.stringify(value) : String(value);
}

function RecordValue({ mode, value, label }: { mode?: PageComponent['recordMode']; value: unknown; label: string }) {
  if (mode === 'status') {
    return ['string', 'number', 'boolean'].includes(typeof value) && value !== '' ? (
      <span className="badge">{displayValue(value)}</span>
    ) : (
      <span className="muted">暂无状态</span>
    );
  }
  if (mode === 'progress') {
    const percent =
      typeof value === 'number'
        ? value
        : typeof value === 'string' && /^\d+(?:\.\d+)?$/.test(value)
          ? Number(value)
          : NaN;
    return Number.isFinite(percent) && percent >= 0 && percent <= 100 ? (
      <span className="page-record-progress">
        <progress max={100} value={percent} aria-label={label} />
        <span>{displayValue(value)}%</span>
      </span>
    ) : (
      <span className="muted">暂无有效进度</span>
    );
  }
  return displayValue(value);
}

export function PageQueryRecord({
  component,
  result,
  preview,
  refresh,
}: {
  component: PageComponent;
  result?: ReadResult;
  preview: boolean;
  refresh: () => void;
}) {
  const title = component.title || '记录详情';
  const one = result && !result.truncated && result.rows.length === 1;
  return (
    <section className="panel dynamic-component" aria-label={title}>
      <div className="panel-head">
        <h3>{title}</h3>
        {component.refreshable && !preview && (
          <button type="button" className="outline" onClick={refresh}>
            刷新
          </button>
        )}
      </div>
      {one ? (
        <dl className="page-record-details">
          {component.columns?.map(({ key, label }) => (
            <div key={key}>
              <dt>{label}</dt>
              <dd>
                <RecordValue mode={component.recordMode} value={valueAt(result.rows[0], key)} label={label} />
              </dd>
            </div>
          ))}
        </dl>
      ) : (
        <p className="muted">
          {preview
            ? '发布后展示符合条件的一条记录'
            : result?.truncated || (result && result.rows.length > 1)
              ? '请缩小查询范围至一条记录'
              : '暂无符合条件的记录'}
        </p>
      )}
    </section>
  );
}
