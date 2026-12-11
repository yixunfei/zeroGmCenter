import { useLayoutEffect, useState } from 'react';
import { act, cleanup, fireEvent, render, renderHook, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import * as platformApi from '../api';
import * as api from './api';
import type { DataField, PreviewRequest, QueryPage } from '../types';
import type { PreviewPlan } from './types';
import { QueryFieldsEditor } from './QueryFieldsEditor';
import { QuestionRequestPanel } from './QuestionRequestPanel';
import { useQueryRun } from './useQueryRun';
import { datasetFixture, questionFixture, resultFixture } from './questionFixtures';

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});
it('orders selected fields and sort priority using buttons and typed choices', () => {
  function Editor() {
    const [value, setValue] = useState(questionFixture.definition);
    return (
      <>
        <QueryFieldsEditor
          datasetId={datasetFixture.id}
          fields={datasetFixture.fields}
          value={value}
          onChange={setValue}
        />
        <output data-testid="definition">{JSON.stringify(value)}</output>
      </>
    );
  }
  render(<Editor />);
  fireEvent.click(screen.getByRole('button', { name: '前移字段 level' }));
  fireEvent.click(screen.getByRole('button', { name: '添加排序' }));
  fireEvent.change(screen.getByRole('combobox', { name: '排序方向 1' }), { target: { value: 'true' } });
  fireEvent.click(screen.getByRole('button', { name: '添加排序' }));
  fireEvent.click(screen.getByRole('button', { name: '提高排序优先级 2' }));
  const value = JSON.parse(screen.getByTestId('definition').textContent || '{}');
  expect(value.fields).toEqual(['level', 'name']);
  expect(value.sort).toEqual([
    { field: 'level', descending: false },
    { field: 'name', descending: true },
  ]);
  expect((screen.getByRole('button', { name: '添加排序' }) as HTMLButtonElement).disabled).toBe(true);
});
it('invalidates an in-flight response even if the user returns to the original definition', async () => {
  let finish!: (value: { result: typeof resultFixture }) => void;
  const pending = new Promise<{ result: typeof resultFixture }>((resolve) => {
    finish = resolve;
  });
  const hook = renderHook(({ key }) => useQueryRun(key), { initialProps: { key: 'A' } });
  act(() => {
    void hook.result.current.run(() => pending);
  });
  hook.rerender({ key: 'B' });
  expect(hook.result.current.busy).toBe(false);
  hook.rerender({ key: 'A' });
  await act(async () => finish({ result: resultFixture }));
  expect(hook.result.current.current).toBeUndefined();
});
it('does not let an old failure overwrite a newer result', async () => {
  let reject!: (error: Error) => void;
  const pending = new Promise<never>((_, fail) => {
    reject = fail;
  });
  const hook = renderHook(() => useQueryRun('A'));
  act(() => {
    void hook.result.current.run(() => pending);
  });
  await act(async () => hook.result.current.run(async () => ({ result: resultFixture })));
  await act(async () => reject(new Error('stale failure')));
  expect(hook.result.current.current?.result).toEqual(resultFixture);
  expect(hook.result.current.current?.error).toBeUndefined();
});
it('keeps a run started as soon as the query is rendered', async () => {
  const hook = renderHook(() => {
    const execution = useQueryRun('A');
    useLayoutEffect(() => {
      void execution.run(async () => ({ result: resultFixture }));
    }, []);
    return execution;
  });
  await act(async () => {});
  expect(hook.result.current.current?.result).toEqual(resultFixture);
});
it('configures native grouped metrics without a code editor', () => {
  function Editor() {
    const [value, setValue] = useState(questionFixture.definition);
    return (
      <>
        <QueryFieldsEditor
          datasetId={datasetFixture.id}
          fields={datasetFixture.fields}
          value={value}
          onChange={setValue}
        />
        <output data-testid="query">{JSON.stringify(value)}</output>
      </>
    );
  }
  render(<Editor />);
  fireEvent.change(screen.getByLabelText('查询方式'), { target: { value: 'summary' } });
  fireEvent.click(screen.getByLabelText('分组：name'));
  fireEvent.click(screen.getByRole('button', { name: '添加指标' }));
  fireEvent.change(screen.getByLabelText('指标类型 2'), { target: { value: 'AVG' } });
  const value = JSON.parse(screen.getByTestId('query').textContent || '{}');
  expect(value.aggregation).toEqual({
    groups: ['name'],
    metrics: [
      { operation: 'COUNT_ROWS', field: null },
      { operation: 'AVG', field: 'level' },
    ],
  });
  expect(value.sort).toEqual([]);
});
it('offers filter-only fields for nested predicates without allowing projection, sort or grouping', () => {
  const fields: DataField[] = [
    ...datasetFixture.fields,
    { name: 'events.score', type: 'INTEGER', nullable: true, filterOnly: true },
  ];
  function Editor() {
    const [value, setValue] = useState(questionFixture.definition);
    return <QueryFieldsEditor datasetId={datasetFixture.id} fields={fields} value={value} onChange={setValue} />;
  }
  render(<Editor />);
  expect(screen.queryByRole('checkbox', { name: /events.score/ })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '添加排序' }));
  expect(screen.queryByRole('option', { name: 'events.score' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '添加条件' }));
  const nested = screen.getByRole('option', { name: 'events.score（嵌套）' });
  expect(nested.getAttribute('value')).toBe('events.score');
  fireEvent.change(screen.getByLabelText('筛选条件字段 1'), { target: { value: 'events.score' } });
  expect(screen.getByText('同一个嵌套数组的条件须由同一个元素满足。')).toBeTruthy();
  fireEvent.change(screen.getByLabelText('查询方式'), { target: { value: 'summary' } });
  expect(screen.queryByRole('checkbox', { name: /events.score/ })).toBeNull();
});
it('edits nested AND and OR groups with typed candidate conditions', () => {
  function Editor() {
    const [value, setValue] = useState(questionFixture.definition);
    return (
      <>
        <QueryFieldsEditor
          datasetId={datasetFixture.id}
          fields={datasetFixture.fields}
          value={value}
          onChange={setValue}
        />
        <output data-testid="definition">{JSON.stringify(value)}</output>
      </>
    );
  }
  render(<Editor />);
  fireEvent.click(screen.getByRole('button', { name: '添加条件组' }));
  fireEvent.change(screen.getByLabelText('组 1 条件值 1'), { target: { value: 'Ada' } });
  fireEvent.click(screen.getByRole('button', { name: '添加子条件组' }));
  fireEvent.change(screen.getByLabelText('条件组 1.1 匹配方式'), { target: { value: 'AND' } });
  fireEvent.change(screen.getByLabelText('组 1.1 条件字段 1'), { target: { value: 'level' } });
  fireEvent.change(screen.getByLabelText('组 1.1 条件比较 1'), { target: { value: 'IN' } });
  fireEvent.change(screen.getByLabelText('组 1.1 条件值 1'), { target: { value: '10\n20' } });
  const definition = () => JSON.parse(screen.getByTestId('definition').textContent || '{}');
  expect(definition().filters).toEqual([]);
  expect(definition().filterGroup).toEqual({
    logic: 'OR',
    filters: [{ field: 'name', operator: 'EQ', value: 'Ada' }],
    groups: [{ logic: 'AND', filters: [{ field: 'level', operator: 'IN', value: ['10', '20'] }] }],
  });
  fireEvent.click(screen.getByRole('button', { name: '移除条件组 1' }));
  expect(definition().filterGroup).toBeNull();
});
it('selects matching arrays and limits each group to fields in its array', () => {
  const fields: DataField[] = [
    ...datasetFixture.fields,
    { name: 'actor', type: 'STRING', nullable: false, filterOnly: true, nestedPaths: ['events'] },
    { name: 'score', type: 'INTEGER', nullable: false, filterOnly: true, nestedPaths: ['events'] },
    { name: 'tag', type: 'STRING', nullable: false, filterOnly: true, nestedPaths: ['events', 'events.details'] },
    { name: 'label', type: 'STRING', nullable: false, filterOnly: true, nestedPaths: ['labels'] },
  ];
  function Editor() {
    const [value, setValue] = useState(questionFixture.definition);
    return (
      <>
        <QueryFieldsEditor datasetId={datasetFixture.id} fields={fields} value={value} onChange={setValue} />
        <output data-testid="definition">{JSON.stringify(value)}</output>
      </>
    );
  }
  render(<Editor />);
  fireEvent.click(screen.getByRole('button', { name: '添加条件组' }));
  fireEvent.click(screen.getByRole('button', { name: '添加同元素子条件组' }));
  const events = screen.getByRole('group', { name: '条件组 1.1' });
  const actor = within(events).getByLabelText('组 1.1 条件字段 1');
  expect(
    within(actor)
      .getAllByRole('option')
      .map((item) => (item as HTMLOptionElement).value),
  ).toEqual(['actor', 'score']);
  fireEvent.change(within(events).getByLabelText('组 1.1 条件值 1'), { target: { value: 'Ada' } });
  fireEvent.click(within(events).getByRole('button', { name: '添加同元素子条件组' }));
  const details = screen.getByRole('group', { name: '条件组 1.1.1' });
  fireEvent.change(within(details).getByLabelText('条件组 1.1.1 匹配方式'), { target: { value: 'NESTED_OR' } });
  fireEvent.change(within(details).getByLabelText('组 1.1.1 条件值 1'), { target: { value: 'rare' } });
  const definition = JSON.parse(screen.getByTestId('definition').textContent ?? '{}');
  expect(definition.filterGroup.groups).toEqual([
    {
      logic: 'NESTED_AND',
      nestedScopeField: 'actor',
      filters: [{ field: 'actor', operator: 'EQ', value: 'Ada' }],
      groups: [
        { logic: 'NESTED_OR', nestedScopeField: 'tag', filters: [{ field: 'tag', operator: 'EQ', value: 'rare' }] },
      ],
    },
  ]);
});
it('configures and removes a scoped timestamp bucket, resetting hour buckets to UTC', async () => {
  const context = { environmentId: 4, regionKey: null, channelKey: null, zoneId: 7 };
  const datasetId = datasetFixture.id;
  const fields: DataField[] = [...datasetFixture.fields, { name: 'createdAt', type: 'DATETIME', nullable: true }];
  const plan: PreviewPlan = {
    datasetId,
    datasetName: datasetFixture.name,
    sourceType: 'TIMESCALEDB',
    routeName: 'events',
    context,
    limit: 1,
    maxBytes: 1024,
    timeoutSeconds: 5,
    enforcedConditionCount: 0,
    paginationMode: 'PREVIEW_ONLY',
    stamp: questionFixture.stamp,
    notices: [],
    timeBucketSupport: 'CALENDAR_ZONES',
  };
  const preview = vi.spyOn(api, 'previewPlan').mockResolvedValue(plan);
  function Editor() {
    const [value, setValue] = useState<PreviewRequest>({ ...questionFixture.definition, context });
    return (
      <>
        <QueryFieldsEditor datasetId={datasetId} fields={fields} value={value} onChange={setValue} />
        <output data-testid="buckets">{JSON.stringify(value.aggregation?.timeBuckets ?? {})}</output>
      </>
    );
  }
  render(<Editor />);
  fireEvent.change(screen.getByLabelText('查询方式'), { target: { value: 'summary' } });
  fireEvent.click(screen.getByLabelText('分组：createdAt'));
  const units = screen.getByRole<HTMLSelectElement>('combobox', { name: '时间粒度 createdAt' });
  await waitFor(() => expect(units.disabled).toBe(false));
  expect(preview).toHaveBeenCalledWith(datasetId, { context, fields: ['createdAt'], filters: [], sort: [], limit: 1 });
  fireEvent.change(units, { target: { value: 'DAY' } });
  fireEvent.change(screen.getByRole('combobox', { name: '日历时区 createdAt' }), {
    target: { value: 'Asia/Shanghai' },
  });
  const buckets = () => JSON.parse(screen.getByTestId('buckets').textContent || '{}');
  expect(buckets()).toEqual({ createdAt: { unit: 'DAY', timeZone: 'Asia/Shanghai' } });
  fireEvent.change(units, { target: { value: 'HOUR' } });
  expect(buckets()).toEqual({ createdAt: { unit: 'HOUR', timeZone: 'UTC' } });
  expect(screen.queryByRole('combobox', { name: '日历时区 createdAt' })).toBeNull();
  fireEvent.click(screen.getByLabelText('分组：createdAt'));
  expect(buckets()).toEqual({});
});
it('retries the same next page after a network failure and closes on definition changes', async () => {
  const page: QueryPage = {
    cursor: 'session',
    sequence: 0,
    returnedRows: 20,
    expiresAt: '2026-10-01T00:00:00Z',
    batch: { fields: [], rows: [], hasMore: true, consistency: 'snapshot' },
  };
  const next = vi
    .spyOn(api, 'nextQueryPage')
    .mockRejectedValueOnce(new Error('network interrupted'))
    .mockRejectedValueOnce(Object.assign(new Error('gateway timeout'), { status: 504 }))
    .mockRejectedValueOnce(Object.assign(new Error('still reading'), { status: 409, code: 'QUERY_CURSOR_BUSY' }))
    .mockResolvedValue({ ...page, sequence: 1, returnedRows: 40 });
  const close = vi.spyOn(api, 'closeQuerySession').mockResolvedValue();
  const hook = renderHook(({ key }) => useQueryRun(key), { initialProps: { key: 'A' } });
  await act(async () => hook.result.current.run(async () => ({ page })));
  await act(async () => hook.result.current.next());
  expect(hook.result.current.current?.page?.sequence).toBe(0);
  await act(async () => hook.result.current.next());
  expect(hook.result.current.current?.page?.sequence).toBe(0);
  await act(async () => hook.result.current.next());
  expect(hook.result.current.current?.page?.sequence).toBe(0);
  await act(async () => hook.result.current.next());
  expect(next.mock.calls.map(([value]) => value.sequence)).toEqual([0, 0, 0, 0]);
  expect(hook.result.current.current?.page?.sequence).toBe(1);
  hook.rerender({ key: 'B' });
  expect(close).toHaveBeenCalledWith('session');
});
it.each([
  [403, 'FORBIDDEN'],
  [409, 'INVALID_STATE'],
  [409, 'QUERY_SCHEMA_DRIFT'],
  [400, 'VALIDATION_ERROR'],
  [504, 'QUERY_TIMEOUT'],
])('clears rows and parameters after a terminal page rejection (%i %s)', async (status, code) => {
  const page: QueryPage = {
    cursor: 'rejected',
    sequence: 0,
    returnedRows: 1,
    expiresAt: '',
    batch: { fields: resultFixture.fields, rows: resultFixture.rows, hasMore: true, consistency: 'snapshot' },
  };
  const next = vi
    .spyOn(api, 'nextQueryPage')
    .mockRejectedValue(Object.assign(new Error('当前页不可继续读取'), { status, code }));
  const close = vi.spyOn(api, 'closeQuerySession').mockResolvedValue();
  const hook = renderHook(() => useQueryRun('saved-query'));
  await act(async () => hook.result.current.run(async () => ({ page }), { parameters: { level: '12' } }));
  await act(async () => hook.result.current.next());

  expect(hook.result.current.current?.error).toBe('当前页不可继续读取');
  expect(hook.result.current.current?.page).toBeUndefined();
  expect(hook.result.current.current?.parameters).toBeUndefined();
  expect(close).toHaveBeenCalledExactlyOnceWith('rejected');
  expect(hook.result.current.exportRequiresRun).toBe(true);
  await act(async () => hook.result.current.next());
  expect(next).toHaveBeenCalledOnce();
  await act(async () =>
    hook.result.current.run(async () => {
      throw new Error('重跑未完成');
    }),
  );
  expect(hook.result.current.exportRequiresRun).toBe(true);
  await act(async () =>
    hook.result.current.run(async () => ({ result: resultFixture }), { parameters: { level: '18' } }),
  );
  expect(hook.result.current.exportRequiresRun).toBe(false);
  expect(hook.result.current.current?.parameters).toEqual({ level: '18' });
});
it('requires a successful read after a parameterized attempt starts, fails or is cancelled', async () => {
  const hook = renderHook(() => useQueryRun('saved-query'));
  const parameters = { level: '12' };
  let reject!: (error: Error) => void;
  const pending = new Promise<never>((_, fail) => {
    reject = fail;
  });
  expect(hook.result.current.exportRequiresRun).toBe(false);
  act(() => {
    void hook.result.current.run(() => pending, { parameters });
  });
  expect(hook.result.current.exportRequiresRun).toBe(true);
  await act(async () => reject(new Error('读取失败')));
  expect(hook.result.current.exportRequiresRun).toBe(true);
  expect(hook.result.current.current?.parameters).toBeUndefined();

  let complete!: (value: { result: typeof resultFixture }) => void;
  const late = new Promise<{ result: typeof resultFixture }>((resolve) => {
    complete = resolve;
  });
  act(() => {
    void hook.result.current.run(() => late, { parameters });
  });
  act(() => hook.result.current.close());
  await act(async () => complete({ result: resultFixture }));
  expect(hook.result.current.exportRequiresRun).toBe(true);
  expect(hook.result.current.current?.parameters).toBeUndefined();

  await act(async () => hook.result.current.run(async () => ({ result: resultFixture }), { parameters }));
  expect(hook.result.current.exportRequiresRun).toBe(false);
  expect(hook.result.current.current?.parameters).toEqual(parameters);
});
it('waits for a successful default read before dropping applied parameters from export', async () => {
  const page: QueryPage = {
    cursor: 'closed',
    sequence: 0,
    returnedRows: 1,
    expiresAt: '',
    batch: { fields: resultFixture.fields, rows: resultFixture.rows, hasMore: true, consistency: 'snapshot' },
  };
  const close = vi.spyOn(api, 'closeQuerySession').mockResolvedValue();
  const hook = renderHook(() => useQueryRun('saved-query'));
  await act(async () => hook.result.current.run(async () => ({ page }), { parameters: { level: '12' } }));
  act(() => hook.result.current.close());
  expect(close).toHaveBeenCalledExactlyOnceWith('closed');
  expect(hook.result.current.exportRequiresRun).toBe(true);
  expect(hook.result.current.current?.parameters).toBeUndefined();

  await act(async () =>
    hook.result.current.run(async () => {
      throw new Error('保存查询读取失败');
    }),
  );
  expect(hook.result.current.exportRequiresRun).toBe(true);
  await act(async () => hook.result.current.run(async () => ({ result: resultFixture })));
  expect(hook.result.current.exportRequiresRun).toBe(false);
  expect(hook.result.current.current?.parameters).toBeUndefined();
});
it('opens a continuous read with edited parameters and preserves them as the draft changes and pages advance', async () => {
  const question = {
    ...questionFixture,
    definition: { ...questionFixture.definition, filters: [{ field: 'level', operator: 'GTE' as const, value: 10 }] },
    presentation: { runParameters: ['level'], metricLabels: {} },
  };
  vi.spyOn(platformApi, 'readableDatasetMetadata').mockResolvedValue({
    aggregate: true,
    exactDistinct: true,
    fields: datasetFixture.fields.map((field) => ({
      ...field,
      selectable: true,
      masked: false,
      filterable: true,
      sortable: true,
      groupable: true,
      exportable: true,
    })),
  });
  const page: QueryPage = {
    cursor: 'params',
    sequence: 0,
    returnedRows: 20,
    expiresAt: '',
    batch: { fields: [], rows: [], hasMore: true, consistency: 'snapshot' },
  };
  const open = vi.spyOn(api, 'openQuestionSession').mockResolvedValue(page);
  const next = vi.spyOn(api, 'nextQueryPage').mockResolvedValue({ ...page, sequence: 1 });
  vi.spyOn(api, 'closeQuerySession').mockResolvedValue();
  function Panel() {
    const execution = useQueryRun('saved-question');
    return (
      <>
        <QuestionRequestPanel question={question} execution={execution} disabled={false} />
        <button type="button" onClick={() => void execution.next()}>
          加载下一页
        </button>
        <output data-testid="applied-parameters" data-sequence={execution.current?.page?.sequence}>
          {JSON.stringify(execution.current?.parameters)}
        </output>
      </>
    );
  }
  render(<Panel />);
  fireEvent.click(screen.getByText('填写运行参数'));
  const input = await screen.findByLabelText('运行参数 level');
  fireEvent.change(input, { target: { value: '12' } });
  fireEvent.click(screen.getByRole('button', { name: '使用参数连续读取' }));
  await waitFor(() => expect(screen.getByTestId('applied-parameters').textContent).toBe('{"level":"12"}'));
  expect(open).toHaveBeenCalledWith(question, { level: '12' });

  fireEvent.change(input, { target: { value: '25' } });
  fireEvent.click(screen.getByRole('button', { name: '加载下一页' }));
  await waitFor(() => expect(screen.getByTestId('applied-parameters').getAttribute('data-sequence')).toBe('1'));
  expect(next).toHaveBeenCalledWith(page);
  expect(screen.getByTestId('applied-parameters').textContent).toBe('{"level":"12"}');
});
it('closes a cursor whose opening response arrived after cancellation', async () => {
  const close = vi.spyOn(api, 'closeQuerySession').mockResolvedValue();
  let resolve!: (value: { page: QueryPage }) => void;
  const promise = new Promise<{ page: QueryPage }>((done) => {
    resolve = done;
  });
  const hook = renderHook(() => useQueryRun('A'));
  act(() => {
    void hook.result.current.run(() => promise);
  });
  act(() => hook.result.current.close());
  await act(async () =>
    resolve({
      page: {
        cursor: 'late',
        sequence: 0,
        returnedRows: 0,
        expiresAt: '',
        batch: { fields: [], rows: [], hasMore: false, consistency: '' },
      },
    }),
  );
  expect(close).toHaveBeenCalledWith('late');
  expect(hook.result.current.current?.page).toBeUndefined();
  expect(hook.result.current.current?.status).toBe('cancelled');
});
