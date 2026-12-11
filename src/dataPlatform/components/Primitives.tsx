import { useId, useState, type ReactNode } from 'react';
import { AlertCircle, Database, LoaderCircle } from 'lucide-react';
import type { Aggregation, ReadResult } from '../types';
import {
  formatGroupLabel,
  formatMetricValue,
  groupFieldsOf,
  isMetricField,
  metricLabelOf,
} from '../questions/resultViews';
import { timeBucketAt } from '../questions/timeBuckets';
import type { MetricFormat } from '../questions/types';

export function InputField({ label, hint, children }: { label: string; hint?: string; children: ReactNode }) {
  return (
    <label className="dp-field">
      <span>{label}</span>
      {children}
      {hint && <small>{hint}</small>}
    </label>
  );
}
export function EmptyState({
  title,
  icon,
  action,
  children,
}: {
  title: string;
  icon?: ReactNode;
  action?: ReactNode;
  children?: ReactNode;
}) {
  return (
    <div className="dp-empty">
      {icon || <Database size={26} />}
      <h3>{title}</h3>
      <p>{children}</p>
      {action}
    </div>
  );
}
export function StatusMessage({ busy, error, retry }: { busy?: boolean; error?: string; retry?: () => void }) {
  if (busy)
    return (
      <div className="dp-message" role="status">
        <LoaderCircle size={16} />
        正在加载…
      </div>
    );
  if (error)
    return (
      <div className="dp-message dp-error" role="alert">
        <AlertCircle size={16} />
        <span>{error}</span>
        {retry && (
          <button type="button" onClick={retry}>
            重试
          </button>
        )}
      </div>
    );
  return null;
}
function rawCell(value: unknown) {
  return value !== null && typeof value === 'object' ? JSON.stringify(value) : String(value);
}
export function ResultReceipt({ receipt }: { receipt: ReadResult['receipt'] }) {
  if (!receipt) return null;
  const label = receipt.origin === 'CACHE' ? '缓存结果' : receipt.origin === 'SHARED' ? '复用同次读取' : '源数据';
  return (
    <>
      <span>
        {label} · 获取于 <time dateTime={receipt.fetchedAt}>{new Date(receipt.fetchedAt).toLocaleString()}</time>
      </span>
      {receipt.approximateMetrics && <span className="dp-badge warning">含来源双精度指标</span>}
    </>
  );
}
export function ResultTable({
  result,
  aggregation,
  metricLabels,
  metricFormats,
  title,
  onDetails,
}: {
  result: ReadResult;
  aggregation?: Aggregation | null;
  metricLabels?: Record<string, string> | null;
  metricFormats?: Record<string, MetricFormat>;
  title?: string | null;
  onDetails?: (group: Record<string, unknown>) => void;
}) {
  const caption = useId();
  const [raw, setRaw] = useState(false);
  const canShowRaw = Object.values(metricFormats ?? {}).some((format) => format.fractionDigits != null);
  const groups = onDetails ? (aggregation?.groups ?? groupFieldsOf(result).map(({ name }) => name)) : [];
  return (
    <section className="dp-results" aria-labelledby={caption}>
      <div className="dp-result-caption" id={caption}>
        <b>{title || '读取结果'}</b>
        <span>
          {result.rows.length} 行{result.completeness !== 'CURSOR_PAGE' && ` · ${result.elapsedMs} ms`}
        </span>
        {result.truncated && <span className="dp-badge warning">预览已截断</span>}
        {result.completeness === 'API_RESPONSE_ONLY' && <span className="dp-badge warning">仅本次 API 响应</span>}
        <ResultReceipt receipt={result.receipt} />
      </div>
      {canShowRaw && (
        <label className="dp-check">
          <input type="checkbox" checked={raw} onChange={(event) => setRaw(event.target.checked)} />
          显示原始精度
        </label>
      )}
      <div className="dp-table-scroll">
        <table>
          <thead>
            <tr>
              {result.fields.map((field) => (
                <th key={field.name}>
                  {/* Metric columns arrive as __gm_metric_N; show the friendly label, keep the raw name in title. */}
                  {isMetricField(field) ? (
                    <span title={field.name}>{metricLabelOf(field, aggregation, metricLabels)}</span>
                  ) : (
                    field.name
                  )}
                  <small>{field.type}</small>
                </th>
              ))}
              {!!groups.length && <th scope="col">分组明细</th>}
            </tr>
          </thead>
          <tbody>
            {result.rows.map((row, index) => (
              <tr key={index}>
                {result.fields.map((field) => {
                  const value = Object.prototype.hasOwnProperty.call(row, field.name) ? row[field.name] : undefined;
                  const bucket = aggregation ? timeBucketAt(aggregation, field.name) : undefined;
                  const formatted = isMetricField(field)
                    ? formatMetricValue(value, raw ? undefined : metricFormats?.[field.name])
                    : value !== null && typeof value === 'object'
                      ? rawCell(value)
                      : formatGroupLabel(value, bucket ? field.type : 'STRING', bucket);
                  return (
                    <td key={field.name} title={rawCell(value)}>
                      {formatted}
                    </td>
                  );
                })}
                {!!groups.length && (
                  <td>
                    {groups.every((name) => Object.prototype.hasOwnProperty.call(row, name)) && (
                      <button
                        type="button"
                        aria-label={`查看第 ${index + 1} 个分组明细`}
                        onClick={() => onDetails?.(Object.fromEntries(groups.map((name) => [name, row[name]])))}
                      >
                        查看明细
                      </button>
                    )}
                  </td>
                )}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {!result.rows.length && <p className="dp-help">没有符合当前条件的数据。</p>}
    </section>
  );
}
