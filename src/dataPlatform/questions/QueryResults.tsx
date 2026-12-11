import { ArrowRight, X } from 'lucide-react';
import type { Aggregation } from '../types';
import { GroupDetailsResult, type Drilldown } from './GroupDetailsResult';
import { ResultCharts } from './ResultCharts';
import type { MetricFormat, QuestionVisualization, SharedQuestionVisualization } from './types';
import { useQueryRun } from './useQueryRun';
import { formatGroupLabel } from './resultViews';

export function QueryResults({
  execution,
  aggregation,
  initialView,
  onSaveView,
  onShareView,
  sharedView,
  metricLabels,
  metricFormats,
  title,
  onDrilldown,
}: {
  execution: ReturnType<typeof useQueryRun>;
  aggregation?: Aggregation | null;
  initialView?: QuestionVisualization | null;
  onSaveView?: (view: QuestionVisualization) => void;
  onShareView?: (view: QuestionVisualization) => void;
  sharedView?: SharedQuestionVisualization | null;
  metricLabels?: Record<string, string>;
  metricFormats?: Record<string, MetricFormat>;
  title?: string | null;
  onDrilldown?: Drilldown;
}) {
  const { current, busy, next, close } = execution;
  const result = current?.result;
  if (result)
    return (
      <GroupDetailsResult
        render={(onDetails) => (
          <>
            {current?.parameters && !!Object.keys(current.parameters).length && (
              <p className="dp-help">
                本次运行参数{' '}
                {Object.entries(current.parameters)
                  .map(([key, value]) => `${key} = ${formatGroupLabel(value, 'STRING')}`)
                  .join(' · ')}
              </p>
            )}
            <ResultCharts
              result={result}
              aggregation={aggregation}
              metricLabels={metricLabels}
              metricFormats={metricFormats}
              title={title}
              initialView={initialView}
              onSaveView={onSaveView}
              onShareView={onShareView}
              sharedView={sharedView}
              onDetails={onDetails}
            />
          </>
        )}
        drilldown={
          result.receipt?.drilldown && onDrilldown
            ? (group, signal) => onDrilldown(group, signal, result.receipt?.drilldownToken)
            : undefined
        }
      />
    );
  const page = current?.page;
  if (!page)
    return busy ? (
      <button onClick={close}>
        <X size={15} />
        取消等待
      </button>
    ) : current?.status ? (
      <p className="dp-help" role="status">
        {current.status === 'cancelled'
          ? '已取消等待。服务端执行仍受查询时限约束。'
          : '当前查询配置已变化，请重新运行。'}
      </p>
    ) : null;
  return (
    <section aria-label="连续查询结果">
      <p className="dp-help">{page.batch.consistency}</p>
      <ResultCharts
        result={{
          fields: page.batch.fields,
          rows: page.batch.rows,
          elapsedMs: 0,
          truncated: false,
          completeness: 'CURSOR_PAGE',
        }}
        aggregation={aggregation}
        metricLabels={metricLabels}
        metricFormats={metricFormats}
        title={title}
        initialView={initialView}
        onSaveView={onSaveView}
        onShareView={onShareView}
        sharedView={sharedView}
        page={{ sequence: page.sequence, hasMore: page.batch.hasMore, returnedRows: page.returnedRows }}
      />
      <div className="dp-actions">
        <span>
          第 {page.sequence + 1} 页 · 已读取 {page.returnedRows} 行{!page.batch.hasMore && ' · 已到末页'}
        </span>
        {page.batch.hasMore && (
          <button disabled={busy} onClick={() => void next()}>
            <ArrowRight size={15} />
            {busy ? '读取中…' : '下一页'}
          </button>
        )}
        <button onClick={close}>
          <X size={15} />
          关闭结果
        </button>
      </div>
      {page.batch.hasMore && (
        <p className="dp-help">
          空闲 2 分钟后会话关闭，最长持续 10 分钟；上限 10 万行。网络失败可重试下一页，不会跳页。
        </p>
      )}
    </section>
  );
}
