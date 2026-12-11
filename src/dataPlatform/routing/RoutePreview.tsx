import { useState } from 'react';
import { Play, ScanLine } from 'lucide-react';
import { useScope } from '../../scope';
import { previewDataset, resolveRoute } from '../api';
import { emptyContext, type Dataset, type ReadResult, type Resolution, type ScopeOptions } from '../types';
import { ResultTable, StatusMessage } from '../components/Primitives';
import { ContextSelector } from './ScopeControls';

export function RoutePreview({
  dataset,
  options,
  revision,
}: {
  dataset: Dataset;
  options: ScopeOptions;
  revision: string;
}) {
  const { environmentId } = useScope();
  const [context, setContext] = useState(() => ({ ...emptyContext(), environmentId: environmentId || null }));
  const [outcome, setOutcome] = useState<{ key: string; resolution: Resolution; result?: ReadResult }>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const fingerprint = JSON.stringify([context, revision, dataset.id]);
  const current = outcome?.key === fingerprint ? outcome : undefined;
  const run = async (read: boolean) => {
    setBusy(true);
    setError('');
    setOutcome(undefined);
    try {
      const resolution = await resolveRoute(dataset.id, context);
      const result =
        read && resolution.status === 'RESOLVED'
          ? await previewDataset(dataset.id, {
              context,
              fields: dataset.fields.filter((field) => !field.filterOnly).map((field) => field.name),
              filters: [],
              sort: [],
              limit: 20,
            })
          : undefined;
      setOutcome({ key: fingerprint, resolution, result });
    } catch (error) {
      setError(error instanceof Error ? error.message : '路由预览失败');
    } finally {
      setBusy(false);
    }
  };
  return (
    <section className="dp-route-preview">
      <h3>
        <ScanLine size={18} /> 路由试算
      </h3>
      <ContextSelector
        value={context}
        options={options}
        onChange={(value) => {
          setContext(value);
          setError('');
        }}
      />
      <div className="dp-actions">
        <button disabled={busy} onClick={() => void run(false)}>
          查看匹配过程
        </button>
        <button className="primary" disabled={busy} onClick={() => void run(true)}>
          <Play size={15} />
          {busy ? '运行中…' : '通过路由读取数据'}
        </button>
      </div>
      <StatusMessage error={error} />
      {current && (
        <>
          <div className={current.resolution.status === 'RESOLVED' ? 'dp-success' : 'dp-message'} role="status">
            {current.resolution.route
              ? `已选中：${current.resolution.route.name} → ${current.resolution.binding?.name}`
              : '没有匹配路由，请调整范围或添加配置。'}
          </div>
          <div className="dp-plan">
            {current.resolution.candidates.map((candidate) => (
              <div key={candidate.routeId}>
                <b>{candidate.name}</b>
                <span>{candidate.reason}</span>
                <small>优先级 {candidate.priority}</small>
              </div>
            ))}
          </div>
          {!!current.resolution.enforcedFilters.length && (
            <p className="dp-help">
              强制范围：
              {current.resolution.enforcedFilters
                .map((filter) => `${filter.field} ${filter.operator} ${String(filter.value)}`)
                .join('；')}
            </p>
          )}
          {current.result && <ResultTable result={current.result} />}
        </>
      )}
    </section>
  );
}
