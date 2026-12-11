import { RefreshCw } from 'lucide-react';
import type { PageComponent } from '../pageSchema';
import type { ReadResult } from '../dataPlatform/types';
import { ChartFrame } from '../dataPlatform/questions/ResultCharts';
import { chartSeriesOf, resultScopeNote, type ChartSeries } from '../dataPlatform/questions/resultViews';

const colors = ['#5274f6', '#16816d', '#a46020', '#7456bc', '#2d7798', '#bb536d', '#567143', '#7e5a4a'];

function PieChart({ series, result, label }: { series: ChartSeries; result: ReadResult; label: string }) {
  const positive = series.rows.filter((row) => (row.num ?? 0) > 0);
  const max = Math.max(0, ...positive.map(({ num }) => num!));
  const total = positive.reduce((sum, { num }) => sum + num! / max, 0);
  if (series.hasNegative) return <p className="muted">饼图需要非负指标，请选择柱状图或折线图。</p>;
  if (!total) return <p className="muted">没有可绘制的正值。</p>;
  const legend = positive.map((row, index) => ({
    ...row,
    color: colors[index % colors.length],
    share: row.num! / max / total,
  }));
  let start = 0;
  const stops = legend.map(({ color, share }) => {
    const end = Math.min(1, start + share);
    const segment = `${color} ${start * 360}deg ${end * 360}deg`;
    start = end;
    return segment;
  });
  return (
    <>
      <p>
        {resultScopeNote(result)}
        {series.invalidCount ? ` · ${series.invalidCount} 个值无法安全转换为数值` : ''}
      </p>
      <div className="page-pie-chart">
        <div
          role="img"
          aria-label={`${label}饼图`}
          className="page-pie"
          style={{ background: `conic-gradient(${stops.join(',')})` }}
        />
        <ul aria-label="图表数据">
          {legend.map((row, index) => (
            <li key={index}>
              <span aria-hidden="true" className="page-asset-swatch" style={{ backgroundColor: row.color }} />
              {row.label} · {String(row.raw)} · {(row.share * 100).toFixed(1)}%
            </li>
          ))}
        </ul>
      </div>
    </>
  );
}

export function PageQueryChart({
  component,
  result,
  refresh,
}: {
  component: PageComponent;
  result?: ReadResult;
  refresh: () => void;
}) {
  const config = component.chart;
  const title = component.title || '查询图表';
  const group = result?.fields.find(({ name }) => name === config?.group);
  const metric = result?.fields.find(({ name }) => name === config?.metric);
  const label = component.columns?.find(({ key }) => key === config?.metric)?.label || metric?.name || '指标';
  return (
    <section className="panel dynamic-component page-query-chart" aria-label={title}>
      <div className="panel-head">
        <h3>{title}</h3>
        {component.refreshable && (
          <button type="button" className="outline" onClick={refresh}>
            <RefreshCw size={14} /> 刷新
          </button>
        )}
      </div>
      {result && config && group && metric && result.rows.length ? (
        config.mode === 'pie' ? (
          <PieChart series={chartSeriesOf(result, group, metric.name)} result={result} label={label} />
        ) : (
          <ChartFrame
            mode={config.mode}
            result={result}
            groupField={group}
            metricName={metric.name}
            metricLabel={label}
          />
        )
      ) : (
        <p className="muted">{result ? '暂无图表数据' : '等待查询结果'}</p>
      )}
    </section>
  );
}
