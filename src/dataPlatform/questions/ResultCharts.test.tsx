import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { QueryResults } from './QueryResults';
import { ResultCharts } from './ResultCharts';
import { chartSeriesOf, formatGroupLabel, formatMetricValue, toChartNumber } from './resultViews';
import type { QuestionVisualization } from './types';
import { useQueryRun } from './useQueryRun';
import type { Aggregation, ReadResult } from '../types';

afterEach(cleanup);

it('rejects chart values that cannot be represented safely while preserving raw values', () => {
  expect(toChartNumber('9007199254740993')).toBeUndefined();
  expect(toChartNumber('123456789012345.6789')).toBeUndefined();
  expect(toChartNumber('22631.25')).toBe(22631.25);
  expect(toChartNumber('-15.5')).toBe(-15.5);
  expect(toChartNumber('')).toBeUndefined();
  expect(toChartNumber('not-a-number')).toBeUndefined();
  expect(toChartNumber('1e-400')).toBeUndefined();
  expect(toChartNumber(null)).toBeNull();
});

it('renders an exact formatted value and uses the configured calendar zone', () => {
  const format = { unit: '元', fractionDigits: 2 };
  expect(formatMetricValue('9007199254740993.125', format)).toBe('9007199254740993.13 元');
  expect(formatMetricValue('-0.0004', format)).toBe('0.00 元');
  expect(formatGroupLabel(null, 'STRING')).toBe('NULL');
  expect(formatGroupLabel(undefined, 'STRING')).toBe('缺失');
  expect(formatGroupLabel('', 'STRING')).toBe('空字符串');
  expect(formatGroupLabel('2026-03-08T00:00:00Z', 'DATETIME', { unit: 'DAY', timeZone: 'America/New_York' })).toBe(
    '2026/03/07',
  );
});

it('counts unsafe numeric values as invalid and keeps their original value', () => {
  const result = chartSeriesOf(
    { ...aggResult, rows: [{ server_id: 's001', __gm_metric_0: '9007199254740993' }] },
    aggResult.fields[0],
    '__gm_metric_0',
  );
  expect(result.invalidCount).toBe(1);
  expect(result.rows[0].raw).toBe('9007199254740993');
  expect(result.rows[0].num).toBeNull();
});

const aggDefinition: Aggregation = {
  groups: ['server_id'],
  metrics: [
    { operation: 'SUM', field: 'balance' },
    { operation: 'COUNT_ROWS', field: null },
  ],
};
const aggResult: ReadResult = {
  fields: [
    { name: 'server_id', type: 'STRING', nullable: true },
    { name: 'created_at', type: 'DATETIME', nullable: true },
    { name: '__gm_metric_0', type: 'DECIMAL', nullable: true },
    { name: '__gm_metric_1', type: 'INTEGER', nullable: true },
  ],
  rows: [
    { server_id: 's001', created_at: '2026-09-17T08:30:00Z', __gm_metric_0: 22631.25, __gm_metric_1: 425 },
    { server_id: null, created_at: null, __gm_metric_0: null, __gm_metric_1: null },
    { server_id: 's-负数', created_at: '2026-09-18T01:00:00Z', __gm_metric_0: -15.5, __gm_metric_1: -8 },
    {
      server_id: '超长标签'.repeat(6),
      created_at: '2026-09-16T00:00:00Z',
      __gm_metric_0: 99.9,
      __gm_metric_1: 40,
    },
  ],
  truncated: false,
  completeness: 'COMPLETE',
  elapsedMs: 120,
};
const plainResult: ReadResult = {
  fields: [
    { name: 'name', type: 'STRING', nullable: false },
    { name: 'level', type: 'INTEGER', nullable: false },
  ],
  rows: [{ name: 'Ada', level: 10 }],
  truncated: false,
  completeness: 'COMPLETE',
  elapsedMs: 5,
};

it('opens the selected raw group using the receipt from the displayed result', async () => {
  const drilldown = vi.fn(async () => plainResult);
  const result = {
    ...aggResult,
    receipt: {
      fetchedAt: '2026-03-09T04:00:00Z',
      origin: 'SOURCE' as const,
      approximateMetrics: false,
      drilldown: true,
      drilldownToken: 'signed-preview-reference',
    },
  };
  function Report() {
    const execution = useQueryRun('relative-report');
    return (
      <>
        <button onClick={() => void execution.run(async () => ({ result }))}>运行统计</button>
        <QueryResults execution={execution} aggregation={aggDefinition} onDrilldown={drilldown} />
      </>
    );
  }
  render(<Report />);
  fireEvent.click(screen.getByRole('button', { name: '运行统计' }));
  fireEvent.click(await screen.findByRole('button', { name: '查看第 2 个分组明细' }));
  expect(await screen.findByText('Ada')).toBeTruthy();
  expect(drilldown).toHaveBeenCalledExactlyOnceWith(
    { server_id: null },
    expect.any(AbortSignal),
    result.receipt.drilldownToken,
  );
});

const barTitles = (container: HTMLElement) =>
  [...container.querySelectorAll<SVGRectElement>('rect.dp-chart-bar title')].map((node) => node.textContent ?? '');

it('shows only the table for non-aggregated results', () => {
  const { container } = render(<ResultCharts result={plainResult} />);
  expect(screen.queryByRole('group', { name: '结果视图切换' })).toBeNull();
  expect(container.querySelector('table')).toBeTruthy();
});

it('offers view switching for aggregated results and keeps raw precision in the table', () => {
  render(<ResultCharts result={aggResult} aggregation={aggDefinition} />);
  expect(screen.getByRole('group', { name: '结果视图切换' })).toBeTruthy();
  expect(screen.getByRole('button', { name: '柱状图' })).toBeTruthy();
  expect(screen.getByRole('button', { name: '折线图' })).toBeTruthy();
  expect(screen.getByText('22631.25')).toBeTruthy();
  expect(screen.getByText('本次结果 · 4 行 · 无更多数据')).toBeTruthy();
});

it('shows friendly metric labels in the table header instead of the raw metric alias', () => {
  render(<ResultCharts result={aggResult} aggregation={aggDefinition} />);
  expect(screen.getByText('合计 balance')).toBeTruthy();
  expect(screen.getByText('记录数')).toBeTruthy();
  expect(screen.queryByText('__gm_metric_0')).toBeNull();
  expect(screen.queryByText('__gm_metric_1')).toBeNull();
});

it('renders a one-shot complete result scope without claiming to be exhaustive', () => {
  render(<ResultCharts result={aggResult} aggregation={aggDefinition} />);
  const caption = screen.getByText('本次结果 · 4 行 · 无更多数据');
  expect(caption.textContent).not.toContain('全部');
});

it('draws bars with raw value labels, skips nulls and marks negatives', () => {
  const { container } = render(<ResultCharts result={aggResult} aggregation={aggDefinition} />);
  fireEvent.click(screen.getByRole('button', { name: '柱状图' }));
  const svg = container.querySelector('svg[role="img"]');
  expect(svg?.getAttribute('aria-label')).toBe('合计 balance柱状图');
  const bars = container.querySelectorAll<SVGRectElement>('rect.dp-chart-bar');
  expect(bars.length).toBe(3);
  expect(container.querySelectorAll('rect.dp-chart-gap').length).toBe(1);
  expect(screen.getByText('1 个空值未绘制')).toBeTruthy();
  expect(screen.getByText('含负值')).toBeTruthy();
  const negative = [...bars].find((bar) => bar.getAttribute('fill') === '#b74338');
  expect(negative).toBeTruthy();
  const valueLabels = [...container.querySelectorAll<SVGTextElement>('.dp-chart-svg text')]
    .map((node) => node.textContent ?? '')
    .filter((text) => /^\d/.test(text) || text.startsWith('-'));
  expect(valueLabels).toContain('22631.25');
  expect(valueLabels).toContain('-15.5');
  expect(barTitles(container)).toContain('s001：22631.25');
  expect(barTitles(container)).toContain('s-负数：-15.5');
});

it('truncates long axis labels but keeps the full text in hover titles', () => {
  const { container } = render(<ResultCharts result={aggResult} aggregation={aggDefinition} />);
  fireEvent.click(screen.getByRole('button', { name: '柱状图' }));
  const longLabel = '超长标签'.repeat(6);
  expect(barTitles(container)).toContain(`${longLabel}：99.9`);
  const axisText = [...container.querySelectorAll<SVGTextElement>('.dp-chart-svg text')]
    .map((node) => node.textContent ?? '')
    .find((text) => text.includes('超长'));
  expect(axisLabelTruncated(axisText ?? '', longLabel)).toBe(true);
});
function axisLabelTruncated(shown: string, full: string) {
  return shown !== full && full.startsWith(shown.replace('…', ''));
}

it('maps metric columns to friendly labels from the aggregation config', () => {
  render(<ResultCharts result={aggResult} aggregation={aggDefinition} />);
  fireEvent.click(screen.getByRole('button', { name: '柱状图' }));
  const options = screen.getByLabelText('图表指标字段').querySelectorAll('option');
  expect([...options].map((option) => option.textContent)).toEqual(['合计 balance', '记录数']);
});

it('draws a line chart broken at null values', () => {
  const { container } = render(<ResultCharts result={aggResult} aggregation={aggDefinition} />);
  fireEvent.click(screen.getByRole('button', { name: '折线图' }));
  const lines = container.querySelectorAll('polyline');
  expect(lines.length).toBe(2);
  expect(container.querySelectorAll('circle').length).toBe(3);
  expect(container.querySelector('svg[role="img"]')?.getAttribute('aria-label')).toBe('合计 balance折线图');
});

it('switches the group field and formats datetime labels locally', () => {
  const { container } = render(<ResultCharts result={aggResult} aggregation={aggDefinition} />);
  fireEvent.click(screen.getByRole('button', { name: '柱状图' }));
  fireEvent.change(screen.getByLabelText('图表分组字段'), { target: { value: 'created_at' } });
  const axisTexts = [...container.querySelectorAll<SVGTextElement>('.dp-chart-svg text')].map(
    (node) => node.textContent ?? '',
  );
  expect(axisTexts.some((text) => text.includes('2026') && !text.includes('T08:30'))).toBe(true);
  expect(barTitles(container)[0]).toMatch(/^2026.*：22631\.25$/);
});

it('switches the metric field and updates bar values', () => {
  const { container } = render(<ResultCharts result={aggResult} aggregation={aggDefinition} />);
  fireEvent.click(screen.getByRole('button', { name: '柱状图' }));
  fireEvent.change(screen.getByLabelText('图表指标字段'), { target: { value: '__gm_metric_1' } });
  expect(barTitles(container)).toContain('s001：425');
  expect(barTitles(container)).toContain('s-负数：-8');
});

it('annotates cursor pages with more groups remaining and never claims completeness', () => {
  render(
    <ResultCharts
      result={aggResult}
      aggregation={aggDefinition}
      page={{ sequence: 0, hasMore: true, returnedRows: 200 }}
    />,
  );
  fireEvent.click(screen.getByRole('button', { name: '柱状图' }));
  const caption = screen.getByText('第 1 页 · 本页 4 个分组 · 还有更多分组');
  expect(caption.textContent).not.toContain('全部');
  expect(screen.getByText('仅绘制本页数据，不含未读取的分组')).toBeTruthy();
});

it('marks truncated results instead of implying a full dataset', () => {
  render(<ResultCharts result={{ ...aggResult, truncated: true }} aggregation={aggDefinition} />);
  expect(screen.getByText('本次结果 · 4 行（已截断）')).toBeTruthy();
});

it('restores a saved initial view with its group and metric selections', () => {
  const { container } = render(
    <ResultCharts
      result={aggResult}
      aggregation={aggDefinition}
      initialView={{ view: 'bar', group: 'created_at', metric: '__gm_metric_1' }}
    />,
  );
  expect(container.querySelector('svg[role="img"]')?.getAttribute('aria-label')).toBe('记录数柱状图');
  expect((screen.getByLabelText('图表分组字段') as HTMLSelectElement).value).toBe('created_at');
  expect((screen.getByLabelText('图表指标字段') as HTMLSelectElement).value).toBe('__gm_metric_1');
  expect(barTitles(container)[0]).toMatch(/^2026.*：425$/);
});

it('falls back to defaults when a saved view references fields no longer present', () => {
  render(
    <ResultCharts
      result={aggResult}
      aggregation={aggDefinition}
      initialView={{ view: 'bar', group: 'removed', metric: 'removed' }}
    />,
  );
  expect((screen.getByLabelText('图表分组字段') as HTMLSelectElement).value).toBe('server_id');
  expect((screen.getByLabelText('图表指标字段') as HTMLSelectElement).value).toBe('__gm_metric_0');
});

it('saves the current view and shares it through explicit buttons', () => {
  const saved: QuestionVisualization[] = [];
  const shared: QuestionVisualization[] = [];
  render(
    <ResultCharts
      result={aggResult}
      aggregation={aggDefinition}
      onSaveView={(view) => saved.push(view)}
      onShareView={(view) => shared.push(view)}
    />,
  );
  expect(screen.queryByRole('button', { name: /采用/ })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '柱状图' }));
  fireEvent.change(screen.getByLabelText('图表指标字段'), { target: { value: '__gm_metric_1' } });
  fireEvent.click(screen.getByRole('button', { name: '保存视图' }));
  expect(saved).toEqual([{ view: 'bar', group: 'server_id', metric: '__gm_metric_1' }]);
  fireEvent.click(screen.getByRole('button', { name: '设为共享' }));
  expect(shared).toEqual([{ view: 'bar', group: 'server_id', metric: '__gm_metric_1' }]);
});

it('offers adopting a shared view, applies it and saves it as the personal default', () => {
  const saved: QuestionVisualization[] = [];
  const { container } = render(
    <ResultCharts
      result={aggResult}
      aggregation={aggDefinition}
      onSaveView={(view) => saved.push(view)}
      sharedView={{
        config: { view: 'line', group: 'created_at', metric: '__gm_metric_1' },
        contributor: 'owner-1',
        updatedAt: '2026-09-18T00:00:00Z',
      }}
    />,
  );
  fireEvent.click(screen.getByRole('button', { name: /采用 owner-1 的共享视图/ }));
  expect(container.querySelector('svg[role="img"]')?.getAttribute('aria-label')).toBe('记录数折线图');
  expect((screen.getByLabelText('图表分组字段') as HTMLSelectElement).value).toBe('created_at');
  expect(saved).toEqual([{ view: 'line', group: 'created_at', metric: '__gm_metric_1' }]);
  expect(screen.queryByRole('button', { name: /采用/ })).toBeNull();
});

it('hides the adopt entry when the shared view already matches the current one', () => {
  render(
    <ResultCharts
      result={aggResult}
      aggregation={aggDefinition}
      sharedView={{
        config: { view: 'table', group: 'server_id', metric: '__gm_metric_0' },
        contributor: 'x',
        updatedAt: '2026-09-18T00:00:00Z',
      }}
    />,
  );
  expect(screen.queryByRole('button', { name: /采用/ })).toBeNull();
});

it('hides persist buttons when no persistence callbacks are provided', () => {
  render(<ResultCharts result={aggResult} aggregation={aggDefinition} />);
  expect(screen.queryByRole('button', { name: '保存视图' })).toBeNull();
  expect(screen.queryByRole('button', { name: '设为共享' })).toBeNull();
});
