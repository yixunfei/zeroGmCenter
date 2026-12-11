import type { AggregateOperation, Aggregation, DataField, ReadResult, TimeBucket, ValueType } from '../types';
import type { MetricFormat, QuestionVisualization } from './types';
import { timeBucketAt } from './timeBuckets';

export type ResultViewMode = 'table' | 'bar' | 'line';

export const RESULT_VIEW_LABELS: Record<ResultViewMode, string> = {
  table: '表格',
  bar: '柱状图',
  line: '折线图',
};

const METRIC_PREFIX = '__gm_metric_';

export const isMetricField = (field: DataField) => field.name.startsWith(METRIC_PREFIX);

export const metricIndex = (field: DataField) => Number(field.name.slice(METRIC_PREFIX.length));

/** 聚合结果判定：后端聚合查询的指标列以 __gm_metric_ 前缀返回。 */
export function isAggregated(result: ReadResult): boolean {
  return result.fields.some(isMetricField);
}

export function groupFieldsOf(result: ReadResult): DataField[] {
  return result.fields.filter((field) => !isMetricField(field));
}

export function metricFieldsOf(result: ReadResult): DataField[] {
  return result.fields.filter(isMetricField);
}

export const AGGREGATE_OPERATION_LABELS: Record<AggregateOperation, string> = {
  COUNT_ROWS: '记录数',
  COUNT_NON_NULL: '非空计数',
  COUNT_DISTINCT: '去重计数',
  SUM: '合计',
  AVG: '平均值',
  MIN: '最小值',
  MAX: '最大值',
};

/** 指标列友好标签：优先从查询的聚合配置还原（如“合计 balance”），无配置时退回“指标 N”。 */
export function metricLabelOf(
  field: DataField,
  aggregation?: Aggregation | null,
  metricLabels?: Record<string, string> | null,
): string {
  if (metricLabels?.[field.name]) return metricLabels[field.name];
  const metric = aggregation?.metrics[metricIndex(field)];
  if (metric)
    return `${AGGREGATE_OPERATION_LABELS[metric.operation] ?? metric.operation}${metric.field ? ` ${metric.field}` : ''}`;
  return `指标 ${metricIndex(field) + 1}`;
}

/**
 * 数值转换：null/undefined → null（空值，跳过绘制）；无法转为有限数值 → undefined（不可绘制）。
 * 不做任何舍入——图表轴与标签直接使用原始值。
 */
export function toChartNumber(value: unknown): number | null | undefined {
  if (value == null) return null;
  if (typeof value === 'number') {
    if (!Number.isFinite(value)) return undefined;
    if (Number.isInteger(value) && !Number.isSafeInteger(value)) return undefined;
    return value;
  }
  if (typeof value !== 'string') return undefined;
  const text = value.trim();
  if (!/^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?$/.test(text)) return undefined;
  const num = Number(text);
  if (!Number.isFinite(num)) return undefined;
  // JavaScript numbers carry at most about 15 significant decimal digits. Reject
  // values that cannot be represented without silently changing the plotted value.
  const significant = text
    .replace(/^[+-]/, '')
    .replace(/[eE].*$/i, '')
    .replace('.', '')
    .replace(/^0+/, '');
  if (num === 0 && significant.length) return undefined;
  if (significant.length > 15) return undefined;
  if (Number.isInteger(num) && !Number.isSafeInteger(num)) return undefined;
  return num;
}

export type ChartRow = { label: string; axisLabel: string; raw: unknown; num: number | null; lineGroup: string };

export type ChartSeries = {
  rows: ChartRow[];
  nullCount: number;
  missingCount: number;
  invalidCount: number;
  hasNegative: boolean;
};

/** 从结果构造图表序列：分组标签按字段类型格式化时间，空值与不可绘制值分别计数。 */
export function chartSeriesOf(
  result: ReadResult,
  groupField: DataField,
  metricName: string,
  aggregation?: Aggregation | null,
): ChartSeries {
  const dimensions = result.fields.filter(
    (field) => aggregation?.groups.includes(field.name) && field.name !== groupField.name,
  );
  const bucket = aggregation ? timeBucketAt(aggregation, groupField.name) : undefined;
  const rows: ChartRow[] = [];
  let nullCount = 0;
  let missingCount = 0;
  let invalidCount = 0;
  let hasNegative = false;
  for (const row of result.rows) {
    const raw = row[metricName];
    const num = toChartNumber(raw);
    if (raw === undefined) missingCount += 1;
    else if (num === null) nullCount += 1;
    else if (num === undefined) invalidCount += 1;
    else if (num < 0) hasNegative = true;
    const selected = formatGroupLabel(row[groupField.name], groupField.type, bucket);
    const labels = dimensions.map((field) =>
      formatGroupLabel(row[field.name], field.type, aggregation ? timeBucketAt(aggregation, field.name) : undefined),
    );
    const lineGroup = JSON.stringify(dimensions.map((field) => [typeof row[field.name], row[field.name]]));
    rows.push({
      label: [selected, ...labels].join(' · '),
      axisLabel: selected,
      raw,
      num: num ?? null,
      lineGroup,
    });
  }
  return { rows, nullCount, missingCount, invalidCount, hasNegative };
}

/** A group label is never sent back as its key. */
export function formatGroupLabel(value: unknown, type: ValueType, bucket?: TimeBucket): string {
  if (value === null) return 'NULL';
  if (value === undefined) return '缺失';
  if (value === '') return '空字符串';
  if (typeof value === 'string' && type === 'DATETIME') {
    const date = new Date(value);
    if (Number.isNaN(date.getTime())) return value;
    const calendar = bucket?.unit === 'DAY' || bucket?.unit === 'WEEK' || bucket?.unit === 'MONTH';
    try {
      return new Intl.DateTimeFormat('zh-CN', {
        timeZone: bucket?.timeZone ?? 'UTC',
        year: 'numeric',
        month: '2-digit',
        ...(bucket?.unit === 'MONTH' ? {} : { day: '2-digit' }),
        ...(calendar ? {} : { hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' }),
      }).format(date);
    } catch {
      return value;
    }
  }
  return String(value);
}

export function formatMetricValue(value: unknown, format?: MetricFormat): string {
  if (value === null || value === undefined || value === '') return formatGroupLabel(value, 'DECIMAL');
  const original = String(value);
  const precision = format?.fractionDigits;
  const displayed = precision == null ? original : roundDecimalText(original, precision);
  return format?.unit ? `${displayed} ${format.unit}` : displayed;
}

function roundDecimalText(raw: string, precision: number): string {
  const match = /^([+-]?)(\d+)(?:\.(\d*))?(?:e([+-]?\d+))?$/i.exec(raw);
  if (!match || !Number.isInteger(precision) || precision < 0 || precision > 8) return raw;
  const [, sign, whole, fraction = '', exponent = '0'] = match;
  const digits = whole + fraction;
  const keep = whole.length + Number(exponent) + precision;
  if (digits.length > 500 || Math.abs(keep) > 500) return raw;
  // Shift the decimal point and round on the original digits, including values beyond Number precision.
  const kept = keep <= 0 ? '0' : digits.slice(0, keep).padEnd(keep, '0');
  const rounded = BigInt(kept) + (keep >= 0 && (digits[keep] ?? '0') >= '5' ? 1n : 0n);
  const scaled = rounded.toString().padStart(precision + 1, '0');
  const value = precision ? `${scaled.slice(0, -precision)}.${scaled.slice(-precision)}` : scaled;
  return sign === '-' && rounded !== 0n ? `-${value}` : value;
}

/** 超长标签截断：仅影响 X 轴显示，悬停 title 保留完整文本。 */
export function truncateLabel(text: string, max: number): string {
  return text.length > max ? `${text.slice(0, max - 1)}…` : text;
}

/** X 轴标签抽样间隔：分组多时隔位显示，避免重叠。 */
export function labelStepOf(count: number): number {
  return Math.max(1, Math.ceil(count / 20));
}

export type PageScope = { sequence: number; hasMore: boolean; returnedRows: number };

/**
 * 结果范围标注：只描述本次拿到的数据，分页时说明是否还有分组，任何情况都不宣称“全部”。
 * 一次性 COMPLETE 结果也只说“无更多数据”，由后端 completeness 支撑，不在前端推断。
 */
export function resultScopeNote(result: ReadResult, page?: PageScope): string {
  const count = result.rows.length;
  if (page) {
    return `第 ${page.sequence + 1} 页 · 本页 ${count} 个分组${page.hasMore ? ' · 还有更多分组' : ' · 已到末页'}`;
  }
  if (result.truncated) return `本次结果 · ${count} 行（已截断）`;
  if (result.completeness === 'COMPLETE') return `本次结果 · ${count} 行 · 无更多数据`;
  return `本次结果 · ${count} 行`;
}

/** Two visualization settings are the same only when view mode and both field selections match. */
export function sameVisualization(a: QuestionVisualization, b: QuestionVisualization): boolean {
  return a.view === b.view && (a.group ?? '') === (b.group ?? '') && (a.metric ?? '') === (b.metric ?? '');
}
