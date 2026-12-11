import { useState } from 'react';
import { BarChart3, Lightbulb, LineChart as LineChartIcon, Save, Share2, Table2 } from 'lucide-react';
import type { Aggregation, DataField, ReadResult } from '../types';
import { ResultReceipt, ResultTable } from '../components/Primitives';
import type { MetricFormat, QuestionVisualization, SharedQuestionVisualization } from './types';
import {
  RESULT_VIEW_LABELS,
  chartSeriesOf,
  groupFieldsOf,
  formatMetricValue,
  isAggregated,
  labelStepOf,
  metricFieldsOf,
  metricLabelOf,
  resultScopeNote,
  sameVisualization,
  truncateLabel,
  type PageScope,
  type ResultViewMode,
} from './resultViews';
import { timeBucketAt, timeBucketLabels } from './timeBuckets';

const ICONS: Record<ResultViewMode, typeof Table2> = {
  table: Table2,
  bar: BarChart3,
  line: LineChartIcon,
};

/**
 * 查询结果视图：聚合结果在表格 / 柱状图 / 折线图间切换，可选择分组轴与数值指标。
 * 表格始终保留原始精度；图表只绘制本次拿到的数据并标注范围，不推断未读取的分组。
 * 保存的问题可传入初始视图（个人偏好优先，其次共享视图）与保存/贡献回调。
 */
export function ResultCharts({
  result,
  aggregation,
  page,
  initialView,
  onSaveView,
  onShareView,
  sharedView,
  metricLabels,
  metricFormats,
  title,
  onDetails,
}: {
  result: ReadResult;
  aggregation?: Aggregation | null;
  page?: PageScope;
  initialView?: QuestionVisualization | null;
  onSaveView?: (view: QuestionVisualization) => void;
  onShareView?: (view: QuestionVisualization) => void;
  sharedView?: SharedQuestionVisualization | null;
  metricLabels?: Record<string, string> | null;
  metricFormats?: Record<string, MetricFormat>;
  title?: string | null;
  onDetails?: (group: Record<string, unknown>) => void;
}) {
  const groups = groupFieldsOf(result);
  const metrics = metricFieldsOf(result);
  const chartable = isAggregated(result) && groups.length > 0 && metrics.length > 0;
  const [mode, setMode] = useState<ResultViewMode>(initialView?.view ?? 'table');
  const [group, setGroup] = useState(
    initialView?.group && groups.some((field) => field.name === initialView.group)
      ? initialView.group
      : (groups[0]?.name ?? ''),
  );
  const [metric, setMetric] = useState(
    initialView?.metric && metrics.some((field) => field.name === initialView.metric)
      ? initialView.metric
      : (metrics[0]?.name ?? ''),
  );
  const table = (
    <ResultTable
      result={result}
      aggregation={aggregation}
      metricLabels={metricLabels}
      metricFormats={metricFormats}
      title={title}
      onDetails={onDetails}
    />
  );
  if (!chartable) return table;
  const groupField = groups.find((field) => field.name === group) ?? groups[0];
  const metricField = metrics.find((field) => field.name === metric) ?? metrics[0];
  const currentView = (): QuestionVisualization => ({
    view: mode,
    group: groupField.name,
    metric: metricField.name,
  });
  const adoptShared = () => {
    const config = sharedView?.config;
    if (!config) return;
    setMode(config.view);
    if (config.group && groups.some((field) => field.name === config.group)) setGroup(config.group);
    if (config.metric && metrics.some((field) => field.name === config.metric)) setMetric(config.metric);
    onSaveView?.(config);
  };
  return (
    <section className="dp-result-view" aria-label="查询结果视图">
      <div className="dp-view-switch">
        <div className="dp-segmented" role="group" aria-label="结果视图切换">
          {(Object.keys(RESULT_VIEW_LABELS) as ResultViewMode[]).map((key) => {
            const Icon = ICONS[key];
            return (
              <button
                type="button"
                key={key}
                aria-pressed={mode === key}
                onClick={() => setMode(key)}
                disabled={mode === key}
              >
                <Icon size={15} />
                {RESULT_VIEW_LABELS[key]}
              </button>
            );
          })}
        </div>
        {mode !== 'table' && (
          <>
            <label className="dp-view-field">
              分组
              <select
                aria-label="图表分组字段"
                value={groupField.name}
                onChange={(event) => setGroup(event.target.value)}
              >
                {groups.map((field) => (
                  <option key={field.name} value={field.name}>
                    {field.name}
                  </option>
                ))}
              </select>
            </label>
            <label className="dp-view-field">
              指标
              <select
                aria-label="图表指标字段"
                value={metricField.name}
                onChange={(event) => setMetric(event.target.value)}
              >
                {metrics.map((field) => (
                  <option key={field.name} value={field.name}>
                    {metricLabelOf(field, aggregation, metricLabels)}
                  </option>
                ))}
              </select>
            </label>
          </>
        )}
        {(onSaveView || onShareView) && (
          <div className="dp-view-persist">
            {onSaveView && (
              <button type="button" onClick={() => onSaveView(currentView())} title="把当前视图保存为我的默认视图">
                <Save size={14} />
                保存视图
              </button>
            )}
            {onShareView && (
              <button
                type="button"
                onClick={() => onShareView(currentView())}
                title="把当前视图贡献为共享视图，其他用户可采用"
              >
                <Share2 size={14} />
                设为共享
              </button>
            )}
          </div>
        )}
      </div>
      {sharedView && !sameVisualization(sharedView.config, currentView()) && (
        <p className="dp-view-adopt">
          <button type="button" onClick={adoptShared}>
            <Lightbulb size={14} />
            采用 {sharedView.contributor} 的共享视图
          </button>
        </p>
      )}
      {mode === 'table' ? (
        <>
          <p className="dp-chart-caption">{resultScopeNote(result, page)}</p>
          {table}
        </>
      ) : (
        <>
          <ChartFrame
            key={`${mode}:${groupField.name}:${metricField.name}`}
            mode={mode}
            result={result}
            groupField={groupField}
            metricName={metricField.name}
            metricLabel={metricLabelOf(metricField, aggregation, metricLabels)}
            format={metricFormats?.[metricField.name]}
            aggregation={aggregation}
            title={title}
            page={page}
          />
          <details className="dp-field-catalog">
            <summary>查看图表数据表</summary>
            {table}
          </details>
        </>
      )}
    </section>
  );
}

export function ChartFrame({
  mode,
  result,
  groupField,
  metricName,
  metricLabel,
  format,
  aggregation,
  title,
  page,
}: {
  mode: 'bar' | 'line';
  result: ReadResult;
  groupField: DataField;
  metricName: string;
  metricLabel: string;
  format?: MetricFormat;
  aggregation?: Aggregation | null;
  title?: string | null;
  page?: PageScope;
}) {
  const series = chartSeriesOf(result, groupField, metricName, aggregation);
  const bucket = aggregation ? timeBucketAt(aggregation, groupField.name) : undefined;
  const notes: string[] = [resultScopeNote(result, page)];
  if (series.nullCount) notes.push(`${series.nullCount} 个空值未绘制`);
  if (series.missingCount) notes.push(`${series.missingCount} 个缺失值未绘制`);
  if (series.invalidCount) notes.push(`${series.invalidCount} 个值无法安全转换为数值`);
  if (series.hasNegative) notes.push('含负值');
  return (
    <div className="dp-results">
      <div className="dp-result-caption">
        {title && <b>{title}</b>}
        <span>
          {metricLabel}
          {format?.unit && `（${format.unit}）`} 按 {groupField.name}
        </span>
        {bucket && (
          <span>
            {timeBucketLabels[bucket.unit]} · {bucket.timeZone}
          </span>
        )}
        <ResultReceipt receipt={result.receipt} />
        {notes.map((note) => (
          <span key={note}>{note}</span>
        ))}
        {page?.hasMore && <span>仅绘制本页数据，不含未读取的分组</span>}
      </div>
      {series.rows.every((row) => row.num == null) ? (
        <p className="dp-help" role="status">
          {series.rows.length ? '本页没有可绘制的数值。' : '没有符合当前条件的数据。'}
        </p>
      ) : (
        <div className="dp-chart-scroll">
          {mode === 'bar' ? (
            <BarChart series={series} ariaLabel={`${metricLabel}柱状图`} format={format} />
          ) : (
            <LineChart series={series} ariaLabel={`${metricLabel}折线图`} format={format} />
          )}
        </div>
      )}
    </div>
  );
}

const VIEWBOX = { width: 680, height: 300 };
const PAD = { left: 64, right: 14, top: 16, bottom: 44 };

type Scale = { y0: number; yOf: (value: number) => number; ticks: { value: number; y: number }[] };

function scaleOf(series: ReturnType<typeof chartSeriesOf>): Scale {
  const drawable = series.rows.map((row) => row.num).filter((num): num is number => num != null);
  const magnitude = Math.max(0, ...drawable.map(Math.abs)) || 1;
  const max = Math.max(0, ...drawable) / magnitude;
  const min = Math.min(0, ...drawable) / magnitude;
  const span = max - min || 1;
  const plotH = VIEWBOX.height - PAD.top - PAD.bottom;
  const yOf = (value: number) => PAD.top + (plotH * (max - value / magnitude)) / span;
  const ticks =
    max === min
      ? [{ value: 0, y: yOf(0) }]
      : [0, 1, 2, 3, 4].map((step) => {
          const scaled = min + ((max - min) * step) / 4;
          return { value: scaled * magnitude, y: PAD.top + (plotH * (max - scaled)) / span };
        });
  return { y0: yOf(0), yOf, ticks };
}

function AxisAndLabels({ series, scale }: { series: ReturnType<typeof chartSeriesOf>; scale: Scale }) {
  const plotW = VIEWBOX.width - PAD.left - PAD.right;
  const bandW = series.rows.length ? plotW / series.rows.length : plotW;
  const step = labelStepOf(series.rows.length);
  return (
    <g>
      {scale.ticks.map((tick) => (
        <g key={tick.y}>
          <line x1={PAD.left} x2={VIEWBOX.width - PAD.right} y1={tick.y} y2={tick.y} stroke="#e7ede7" strokeWidth={1} />
          <text x={PAD.left - 8} y={tick.y + 4} textAnchor="end" fontSize={11} fill="#84928d">
            {Number(tick.value.toPrecision(5)).toString()}
          </text>
        </g>
      ))}
      <line
        x1={PAD.left}
        x2={VIEWBOX.width - PAD.right}
        y1={scale.y0}
        y2={scale.y0}
        stroke="#9fb2a8"
        strokeWidth={1.5}
      />
      {series.rows.map((row, index) =>
        index % step === 0 ? (
          <text
            key={index}
            x={PAD.left + bandW * (index + 0.5)}
            y={VIEWBOX.height - 24}
            textAnchor="middle"
            fontSize={11}
            fill="#6b7c76"
          >
            {truncateLabel(row.axisLabel, Math.max(10, Math.min(22, Math.floor((bandW * step) / 6))))}
          </text>
        ) : null,
      )}
    </g>
  );
}

type ChartProps = { series: ReturnType<typeof chartSeriesOf>; ariaLabel: string; format?: MetricFormat };

function BarChart({ series, ariaLabel, format }: ChartProps) {
  const scale = scaleOf(series);
  const plotW = VIEWBOX.width - PAD.left - PAD.right;
  const bandW = series.rows.length ? plotW / series.rows.length : plotW;
  const barW = Math.max(2, Math.min(30, bandW * 0.66));
  const showValues = series.rows.length <= 12;
  return (
    <svg
      className="dp-chart-svg"
      viewBox={`0 0 ${VIEWBOX.width} ${VIEWBOX.height}`}
      role="img"
      aria-label={ariaLabel}
      preserveAspectRatio="xMidYMid meet"
    >
      <AxisAndLabels series={series} scale={scale} />
      {series.rows.map((row, index) => {
        const x = PAD.left + bandW * (index + 0.5);
        if (row.num == null) {
          return (
            <rect
              key={index}
              className="dp-chart-gap"
              x={x - barW / 2}
              y={scale.y0 - 1}
              width={barW}
              height={2}
              fill="#dce5e2"
            >
              <title>{`${row.label}：${row.raw === null ? '空值' : row.raw === undefined ? '缺失' : '无法绘制'}`}</title>
            </rect>
          );
        }
        const y = row.num >= 0 ? scale.yOf(row.num) : scale.y0;
        const height = Math.max(1, Math.abs(scale.y0 - scale.yOf(row.num)));
        return (
          <g key={index}>
            <rect
              className="dp-chart-bar"
              x={x - barW / 2}
              y={y}
              width={barW}
              height={height}
              fill={row.num < 0 ? '#b74338' : '#126b5d'}
            >
              <title>{`${row.label}：${String(row.raw)}${format?.unit ? ` ${format.unit}` : ''}`}</title>
            </rect>
            {showValues && (
              <text x={x} y={row.num >= 0 ? y - 5 : y + height + 12} textAnchor="middle" fontSize={10} fill="#41605a">
                {formatMetricValue(row.raw, format)}
              </text>
            )}
          </g>
        );
      })}
    </svg>
  );
}

const LINE_COLORS = ['#126b5d', '#4460a1', '#9c4b22', '#7651a5', '#467028', '#a14257'];
type LinePoint = { index: number; num: number };

function lineGroups(rows: ReturnType<typeof chartSeriesOf>['rows']) {
  const groups = new Map<string, { color: string; segments: LinePoint[][] }>();
  rows.forEach((row, index) => {
    const group = groups.get(row.lineGroup) ?? {
      color: LINE_COLORS[groups.size % LINE_COLORS.length],
      segments: [[]],
    };
    groups.set(row.lineGroup, group);
    const segment = group.segments[group.segments.length - 1];
    if (row.num != null) segment.push({ index, num: row.num });
    else if (segment.length) group.segments.push([]);
  });
  return groups;
}

function LineChart({ series, ariaLabel, format }: ChartProps) {
  const scale = scaleOf(series);
  const plotW = VIEWBOX.width - PAD.left - PAD.right;
  const bandW = series.rows.length ? plotW / series.rows.length : plotW;
  const xOf = (index: number) => PAD.left + bandW * (index + 0.5);
  const groups = lineGroups(series.rows);
  return (
    <>
      <svg
        className="dp-chart-svg"
        viewBox={`0 0 ${VIEWBOX.width} ${VIEWBOX.height}`}
        role="img"
        aria-label={ariaLabel}
        preserveAspectRatio="xMidYMid meet"
      >
        <AxisAndLabels series={series} scale={scale} />
        {[...groups].map(([key, group]) => (
          <g key={key}>
            {group.segments
              .filter((segment) => segment.length)
              .map((segment, index) => (
                <polyline
                  key={index}
                  className="dp-chart-line"
                  points={segment.map((point) => `${xOf(point.index)},${scale.yOf(point.num)}`).join(' ')}
                  fill="none"
                  stroke={group.color}
                  strokeWidth={2}
                />
              ))}
          </g>
        ))}
        {series.rows.map((row, index) =>
          row.num == null ? null : (
            <circle key={index} cx={xOf(index)} cy={scale.yOf(row.num)} r={3.5} fill={groups.get(row.lineGroup)?.color}>
              <title>{`${row.label}：${String(row.raw)}${format?.unit ? ` ${format.unit}` : ''}`}</title>
            </circle>
          ),
        )}
      </svg>
      {groups.size > 1 && <p className="dp-chart-caption">折线按其余维度分别连接，完整分组值见数据表。</p>}
    </>
  );
}
