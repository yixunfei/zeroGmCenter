import { useState } from 'react';
import { GitCompareArrows, RefreshCw } from 'lucide-react';
import { connectionMetadataDiff } from '../api';
import type { Connection, MetadataDiffView } from '../types';
import { StatusMessage } from '../components/Primitives';

/** Field-difference copy ordered by severity; unknown kinds render their raw code. */
const DIFF_KINDS: Record<
  string,
  { label: (d: MetadataDiffView['bindings'][number]['differences'][number]) => string; tone: string }
> = {
  MISSING_IN_SOURCE: {
    label: (d) => `字段已从源中消失：${d.logical} → ${d.physical}（原类型 ${d.expectedType ?? '未知'}）`,
    tone: 'danger',
  },
  TYPE_CHANGED: {
    label: (d) => `类型变化：${d.logical} → ${d.physical}，${d.expectedType} → ${d.actualType}`,
    tone: 'danger',
  },
  FIELD_USAGE_CHANGED: {
    label: (d) => `${d.logical} → ${d.physical} 的嵌套筛选用途发生变化`,
    tone: 'danger',
  },
  UNMAPPED_SOURCE_FIELD: {
    label: (d) => `源新增未映射字段：${d.physical}（${d.actualType}）`,
    tone: '',
  },
};

/**
 * On-demand metadata sync check: compares dataset bindings against the live source. Nothing is
 * scanned until the user clicks — the list view never triggers source access.
 */
export function MetadataSyncCheck({ source }: { source: Connection }) {
  const [result, setResult] = useState<MetadataDiffView | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const run = async () => {
    setBusy(true);
    setError('');
    try {
      setResult(await connectionMetadataDiff(source.id));
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : '无法检查元数据差异');
    } finally {
      setBusy(false);
    }
  };
  return (
    <details className="dp-history dp-metadata-check">
      <summary>元数据同步差异</summary>
      <p className="dp-help">按需对比本连接上启用的数据集绑定与当前源字段；不会自动扫描，列表刷新不触发检查。</p>
      <div className="dp-actions">
        <button className="primary" disabled={busy} onClick={() => void run()}>
          <GitCompareArrows size={15} />
          {busy ? '正在对比…' : '检查元数据差异'}
        </button>
        {result && (
          <button disabled={busy} onClick={() => void run()}>
            <RefreshCw size={15} />
            重新检查
          </button>
        )}
      </div>
      <StatusMessage error={error} />
      {result && result.bindings.length === 0 && (
        <p className="dp-help">当前没有启用的数据集绑定使用此连接，无需对比。</p>
      )}
      {result?.bindings.map((binding) => (
        <article key={binding.bindingId} className="dp-metadata-binding">
          <header>
            <b>{binding.bindingName}</b>
            <span
              className={`dp-badge ${
                binding.status === 'DRIFTED' || binding.status === 'SOURCE_UNAVAILABLE' ? 'danger' : 'success'
              }`}
            >
              {binding.status === 'OK'
                ? '一致'
                : binding.status === 'DRIFTED'
                  ? '存在差异'
                  : binding.status === 'SOURCE_UNAVAILABLE'
                    ? '源不可用'
                    : binding.status}
            </span>
            <small>
              {binding.datasetName} · {binding.namespace ? `${binding.namespace} / ` : ''}
              {binding.object}
            </small>
          </header>
          {binding.message && <p className="dp-inline-error">{binding.message}</p>}
          {binding.differences.length === 0 && binding.status === 'OK' && (
            <p className="dp-help">绑定字段与当前源完全一致。</p>
          )}
          {binding.differences.length > 0 && (
            <ul>
              {binding.differences.map((difference, index) => {
                const kind = DIFF_KINDS[difference.kind];
                return (
                  <li key={index} className={kind?.tone || ''}>
                    {kind ? kind.label(difference) : `${difference.kind}: ${difference.physical ?? ''}`}
                  </li>
                );
              })}
            </ul>
          )}
        </article>
      ))}
    </details>
  );
}
