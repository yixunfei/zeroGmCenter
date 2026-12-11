import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { MemoryRouter, useNavigate } from 'react-router-dom';
import { DynamicPageRenderer } from './DynamicPageRenderer';
import { NoticeProvider } from '../notifications';
import { executeModule, readModule, runPageQuery } from '../adminApi';
import { runQuestion } from '../dataPlatform/questions/api';
import { executionLimits, exportQuery, type Job } from '../dataPlatform/execution/api';
import { getCommandTaskStatus, previewCommand, submitCommand } from '../enterpriseApi';

vi.mock('../adminApi', () => ({
  executeModule: vi.fn(),
  executeDataSource: vi.fn(),
  readModule: vi.fn(),
  runPageQuery: vi.fn(),
}));
vi.mock('../auth', () => ({ useAuth: () => ({ user: { role: 'OPERATOR' } }), hasPermission: () => true }));
vi.mock('../scope', () => ({ useScope: () => ({ gameId: 12 }) }));
vi.mock('../dataPlatform/questions/api', () => ({ runQuestion: vi.fn() }));
vi.mock('../dataPlatform/execution/api', () => ({ executionLimits: vi.fn(), exportQuery: vi.fn() }));
vi.mock('../enterpriseApi', () => ({ previewCommand: vi.fn(), submitCommand: vi.fn(), getCommandTaskStatus: vi.fn() }));

const mockedExecuteModule = vi.mocked(executeModule);
const mockedReadModule = vi.mocked(readModule);

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

function renderPage(config: object, options: { preview?: boolean; entry?: string; revision?: number } = {}) {
  return render(
    <MemoryRouter initialEntries={[options.entry || '/']}>
      <NoticeProvider>
        <Move />
        <DynamicPageRenderer
          preview={options.preview}
          page={{
            name: '测试页面',
            moduleKey: 'test',
            configJson: JSON.stringify(config),
            route: '/custom',
            revision: options.revision,
          }}
        />
      </NoticeProvider>
    </MemoryRouter>,
  );
}

function Move() {
  const navigate = useNavigate();
  return <button onClick={() => navigate('/custom?playerId=p-2')}>切换玩家</button>;
}

describe('DynamicPageRenderer', () => {
  it('preserves an internal page link in a published snapshot and disables it during author preview', () => {
    const button = {
      id: 'open-page',
      type: 'button',
      title: '打开玩家页',
      dataSource: { type: 'page', pageRoute: '/custom/player-history' },
    };
    const config = { version: 1, components: [button] };
    const author = renderPage(config, { preview: true, revision: 1 });
    const previewButton = screen.getByRole('button', { name: '打开玩家页' }) as HTMLButtonElement;
    expect(previewButton.disabled).toBe(true);
    author.unmount();
    renderPage(config, { revision: 1 });
    expect(screen.getByRole('link', { name: '打开玩家页' }).getAttribute('href')).toBe('/custom/player-history');
    expect(mockedExecuteModule).not.toHaveBeenCalled();
  });
  it('offers a governed export only for a published table using the saved query as-is', async () => {
    const source = { type: 'query', id: 41, version: 0 };
    const table = {
      id: 'export-table',
      type: 'table',
      dataSource: source,
      exportable: true,
      columns: [{ key: 'name', label: '名称' }],
    };
    const config = { version: 1, components: [table] };
    const preview = renderPage(config, { preview: true, revision: 1 });
    expect(screen.queryByRole('region', { name: '保存查询导出' })).toBeNull();
    preview.unmount();

    vi.mocked(runPageQuery).mockResolvedValue({
      fields: [],
      rows: [{ name: 'Ada' }],
      truncated: false,
      completeness: 'COMPLETE',
      elapsedMs: 1,
    });
    const filtered = renderPage(
      {
        ...config,
        components: [
          {
            ...table,
            dataSource: {
              ...source,
              queryFilters: { name: { source: 'static', value: 'Ada' } },
            },
          },
        ],
      },
      { revision: 1 },
    );
    await screen.findByText('Ada');
    expect(screen.queryByRole('region', { name: '保存查询导出' })).toBeNull();
    filtered.unmount();

    vi.mocked(runQuestion).mockResolvedValue({
      fields: [],
      rows: [{ name: 'Lin' }],
      truncated: false,
      completeness: 'COMPLETE',
      elapsedMs: 1,
    });
    vi.mocked(executionLimits).mockResolvedValue({ rows: 100, bytes: 1000, dailyRows: 1000, retentionSeconds: 3600 });
    vi.mocked(exportQuery).mockResolvedValue({ id: 19, status: 'QUEUED', approvalState: 'PENDING' } as Job);
    renderPage(config, { revision: 1 });
    const exportPanel = await screen.findByRole('region', { name: '保存查询导出' });
    expect(within(exportPanel).queryByRole('button', { name: '创建定时导出' })).toBeNull();
    fireEvent.change(within(exportPanel).getByLabelText('导出格式'), { target: { value: 'JSON' } });
    fireEvent.click(within(exportPanel).getByRole('button', { name: '导出完整结果' }));
    await within(exportPanel).findByText(/任务 #19 已提交，等待审批/);
    expect(exportQuery).toHaveBeenCalledExactlyOnceWith(41, 0, expect.any(String), 'JSON');
  });
  it('restores form defaults and ignores validation completed after reset', async () => {
    let finish!: (response: unknown) => void;
    mockedReadModule.mockReturnValueOnce(
      new Promise((resolve) => {
        finish = resolve;
      }),
    );
    renderPage({
      version: 1,
      layout: { columns: 12 },
      components: [
        {
          id: 'form',
          type: 'form',
          dataSource: { type: 'module', moduleKey: 'save' },
          fields: [
            {
              key: 'name',
              label: '名称',
              type: 'text',
              defaultValue: '默认值',
              remote: { validation: { moduleKey: 'check', parameter: 'value', path: 'valid' } },
            },
          ],
        },
      ],
    });
    const input = screen.getByRole('textbox', { name: '名称' });
    fireEvent.change(input, { target: { value: '编辑值' } });
    fireEvent.click(screen.getByRole('button', { name: /^提交$/ }));
    await waitFor(() =>
      expect(mockedReadModule).toHaveBeenCalledWith('check', { value: '编辑值' }, expect.any(AbortSignal)),
    );
    fireEvent.click(screen.getByRole('button', { name: '重置表单' }));
    expect((screen.getByRole('textbox', { name: '名称' }) as HTMLInputElement).value).toBe('默认值');
    expect(mockedReadModule.mock.calls[0][2]?.aborted).toBe(true);
    await act(async () => finish({ valid: true }));
    expect(mockedExecuteModule).not.toHaveBeenCalled();
  });

  it('rejects cyclic tree options and submits the selected exact node ID after retry', async () => {
    const root = '9007199254740993';
    const leaf = '9007199254740995';
    mockedReadModule
      .mockResolvedValueOnce({
        items: [
          { id: root, parent: leaf, label: '分组' },
          { id: leaf, parent: root, label: '子项' },
        ],
      })
      .mockResolvedValueOnce({
        items: [
          { id: root, parent: null, label: '分组' },
          { id: leaf, parent: root, label: '子项' },
        ],
      });
    mockedExecuteModule.mockResolvedValue({});
    renderPage({
      version: 1,
      layout: { columns: 12 },
      components: [
        {
          id: 'selection',
          type: 'form',
          dataSource: { type: 'module', moduleKey: 'save' },
          fields: [
            {
              key: 'choice',
              label: '节点',
              type: 'treeSelect',
              required: true,
              remote: {
                options: {
                  moduleKey: 'tree',
                  parameter: 'q',
                  path: 'items',
                  valueField: 'id',
                  labelField: 'label',
                  parentField: 'parent',
                },
              },
            },
          ],
        },
      ],
    });
    fireEvent.click(await screen.findByRole('button', { name: '重试读取节点' }));
    const picker = screen.getByRole('group', { name: '节点' });
    fireEvent.click(await within(picker).findByText('分组', { exact: true }));
    fireEvent.click(within(picker).getByRole('button', { name: /^子项$/ }));
    expect(within(picker).getByRole('status').textContent).toBe('已选择 子项');
    fireEvent.click(screen.getByRole('button', { name: /^提交$/ }));
    await waitFor(() =>
      expect(mockedExecuteModule).toHaveBeenCalledWith(
        'save',
        { choice: leaf },
        expect.any(String),
        expect.any(AbortSignal),
      ),
    );
  });

  it('renders preview without executing remote modules', async () => {
    renderPage(
      { version: 1, layout: { columns: 12 }, components: [{ id: 'text', type: 'text', content: 'hello' }] },
      { preview: true },
    );
    expect(await screen.findByText('hello')).toBeTruthy();
    expect(mockedExecuteModule).not.toHaveBeenCalled();
  });

  it('resolves URL parameter bindings for data loading', async () => {
    mockedReadModule.mockResolvedValue({ items: [{ id: 'p-1' }] });
    renderPage(
      {
        version: 1,
        layout: { columns: 12 },
        components: [
          {
            id: 'table',
            type: 'table',
            title: '玩家',
            dataSource: {
              type: 'module',
              moduleKey: 'players',
              params: { playerId: { source: 'url', key: 'playerId' } },
            },
            columns: [{ key: 'id', label: 'ID' }],
          },
        ],
      },
      { entry: '/custom?playerId=p-1' },
    );
    await waitFor(() =>
      expect(mockedReadModule).toHaveBeenCalledWith('players', { playerId: 'p-1' }, expect.any(AbortSignal)),
    );
    expect(await screen.findByText('p-1')).toBeTruthy();
  });

  it('keeps component loading independent from action loading', async () => {
    mockedReadModule.mockResolvedValue({ online: 1 });
    mockedExecuteModule.mockResolvedValue({ data: { online: 1 } } as any);
    renderPage({
      version: 1,
      layout: { columns: 12 },
      components: [
        { id: 'stats', type: 'stats', title: '统计', dataSource: { type: 'module', moduleKey: 'overview' } },
        {
          id: 'run',
          type: 'button',
          title: '执行',
          dataSource: { type: 'module', moduleKey: 'overview' },
          parameters: { action: 'refresh' },
        },
      ],
    });
    const button = await screen.findByRole('button', { name: '执行' });
    expect((button as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(button);
    await waitFor(() =>
      expect(mockedExecuteModule).toHaveBeenCalledWith(
        'overview',
        { action: 'refresh' },
        expect.any(String),
        expect.any(AbortSignal),
      ),
    );
  });

  it('converts typed form values and shows required-field errors', async () => {
    mockedExecuteModule.mockResolvedValue({ data: { ok: true } } as any);
    renderPage({
      version: 1,
      layout: { columns: 12 },
      components: [
        {
          id: 'form',
          type: 'form',
          title: '操作',
          dataSource: { type: 'module', moduleKey: 'grant' },
          fields: [
            { key: 'quantity', label: '数量', type: 'number', required: true },
            { key: 'notify', label: '通知玩家', type: 'checkbox' },
          ],
        },
      ],
    });
    const submit = await screen.findByRole('button', { name: '提交' });
    fireEvent.click(submit);
    expect(await screen.findByText('数量不能为空')).toBeTruthy();
    expect(mockedExecuteModule).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText('数量'), { target: { value: '12' } });
    fireEvent.click(screen.getByLabelText('通知玩家'));
    fireEvent.click(submit);
    await waitFor(() =>
      expect(mockedExecuteModule).toHaveBeenCalledWith(
        'grant',
        { quantity: 12, notify: true },
        expect.any(String),
        expect.any(AbortSignal),
      ),
    );
  });

  it('omits hidden and disabled values and submits typed parameter bindings only', async () => {
    mockedExecuteModule.mockResolvedValue({ data: { ok: true } } as any);
    renderPage(
      {
        version: 1,
        components: [
          {
            id: 'rules',
            type: 'form',
            dataSource: {
              type: 'module',
              moduleKey: 'grant',
              formInputMode: 'bindings',
              params: {
                amount: { source: 'field', key: 'quantity' },
                reason: { source: 'field', key: 'reason' },
                note: { source: 'field', key: 'note' },
                game: { source: 'scope', key: 'gameId' },
                reference: { source: 'url', key: 'ref', value: 'manual' },
                dryRun: { source: 'static', value: false },
              },
            },
            fields: [
              {
                key: 'reason',
                label: '理由',
                type: 'text',
                requiredWhen: { field: 'quantity', op: 'notEmpty' },
                disabledWhen: { field: 'advanced', op: 'eq', value: false },
              },
              { key: 'note', label: '备注', type: 'text', visibleWhen: { field: 'reason', op: 'notEmpty' } },
              { key: 'quantity', label: '数量', type: 'number', required: true },
              { key: 'advanced', label: '高级选项', type: 'checkbox', defaultValue: true },
            ],
          },
        ],
      },
      { entry: '/custom?ref=campaign' },
    );

    fireEvent.change(screen.getByLabelText('数量'), { target: { value: '12' } });
    const submit = screen.getByRole('button', { name: '提交' });
    fireEvent.click(submit);
    expect(screen.getByRole('alert').textContent).toBe('理由不能为空');
    fireEvent.change(screen.getByLabelText('理由'), { target: { value: 'original' } });
    fireEvent.change(screen.getByLabelText('备注'), { target: { value: 'hidden' } });
    fireEvent.click(screen.getByLabelText('高级选项'));
    expect((screen.getByLabelText('理由') as HTMLInputElement).disabled).toBe(true);
    expect(screen.queryByLabelText('备注')).toBeNull();
    fireEvent.click(submit);
    await waitFor(() =>
      expect(mockedExecuteModule).toHaveBeenCalledWith(
        'grant',
        { amount: 12, game: 12, reference: 'campaign', dryRun: false },
        expect.any(String),
        expect.any(AbortSignal),
      ),
    );
  });

  it('disables preview actions and isolates a failed component from its neighbor', async () => {
    mockedReadModule.mockRejectedValueOnce(new Error('独立读取失败'));
    const config = {
      version: 1,
      components: [
        { id: 'note', type: 'text', content: '页面仍可用' },
        { id: 'stats', type: 'stats', dataSource: { type: 'module', moduleKey: 'stats' } },
        { id: 'action', type: 'button', title: '操作', dataSource: { type: 'module', moduleKey: 'mutate' } },
      ],
    };
    const preview = renderPage(config, { preview: true });
    expect((screen.getByRole('button', { name: '操作' }) as HTMLButtonElement).disabled).toBe(true);
    expect(mockedReadModule).not.toHaveBeenCalled();
    expect(mockedExecuteModule).not.toHaveBeenCalled();
    preview.unmount();
    renderPage(config);
    expect(await screen.findByText('独立读取失败')).toBeTruthy();
    expect(screen.getByText('页面仍可用')).toBeTruthy();
    mockedReadModule.mockResolvedValueOnce({ 在线人数: 7 });
    fireEvent.click(screen.getByRole('button', { name: '重试' }));
    expect(await screen.findByText('在线人数')).toBeTruthy();
  });

  it('aborts the previous query and discards its late result after navigation', async () => {
    let late: (data: unknown) => void = () => undefined;
    const pending = new Promise((resolve) => {
      late = resolve;
    });
    mockedReadModule.mockReturnValueOnce(pending).mockResolvedValueOnce({ items: [{ id: 'new-player' }] });
    renderPage(
      {
        version: 1,
        components: [
          {
            id: 'players',
            type: 'table',
            dataSource: {
              type: 'module',
              moduleKey: 'players',
              params: {
                playerId: { source: 'url', key: 'playerId' },
              },
            },
            dataPath: 'items',
          },
        ],
      },
      { entry: '/custom?playerId=p-1' },
    );
    await waitFor(() => expect(mockedReadModule).toHaveBeenCalledTimes(1));
    const signal = mockedReadModule.mock.calls[0][2];
    fireEvent.click(screen.getByRole('button', { name: '切换玩家' }));
    expect(await screen.findByText('new-player')).toBeTruthy();
    expect(signal?.aborted).toBe(true);
    await act(async () => late({ items: [{ id: 'old-player' }] }));
    expect(screen.queryByText('old-player')).toBeNull();
  });

  it('runs the pinned saved query and renders only selected columns with truncation status', async () => {
    vi.mocked(runQuestion).mockResolvedValue({
      fields: [],
      rows: [{ shown: '可见值', hidden: '未选字段值' }],
      truncated: true,
      completeness: 'DATABASE_QUERY',
      elapsedMs: 1,
    });
    renderPage({
      version: 1,
      components: [
        {
          id: 'rows',
          type: 'table',
          dataSource: { type: 'query', id: 123, version: 0 },
          columns: [{ key: 'shown', label: '公开字段' }],
        },
      ],
    });
    expect(await screen.findByRole('cell', { name: '可见值' })).toBeTruthy();
    expect(screen.getByText('查询结果已截断')).toBeTruthy();
    expect(screen.queryByText('未选字段值')).toBeNull();
    expect(runQuestion).toHaveBeenCalledWith({ id: 123, version: 0 }, expect.any(AbortSignal));
  });

  it('executes a published query only after its input is applied and clears it on reset', async () => {
    vi.mocked(runPageQuery).mockResolvedValue({
      fields: [],
      rows: [{ player: 'Lin' }],
      truncated: false,
      completeness: 'DATABASE_QUERY',
      elapsedMs: 1,
    });
    renderPage(
      {
        version: 1,
        components: [
          {
            id: 'players',
            title: '玩家列表',
            type: 'table',
            dataSource: {
              type: 'query',
              id: 2,
              version: 0,
              queryFilters: { player: { source: 'input' }, score: { source: 'url', key: 'score' } },
            },
            columns: [{ key: 'player', label: '玩家' }],
          },
        ],
      },
      { entry: '/custom?score=30', revision: 4 },
    );
    expect(runPageQuery).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('player'), { target: { value: 'Lin' } });
    expect(runPageQuery).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: '查询' }));
    expect(await screen.findByRole('cell', { name: 'Lin' })).toBeTruthy();
    expect(runPageQuery).toHaveBeenCalledWith(
      '/custom',
      4,
      'players',
      { player: 'Lin', score: '30' },
      expect.any(AbortSignal),
    );
    fireEvent.click(screen.getByRole('button', { name: '重置' }));
    expect(screen.queryByRole('cell', { name: 'Lin' })).toBeNull();
    expect(runQuestion).not.toHaveBeenCalled();
  });

  it('uses only the declared row output and clears dependent data when selection is removed', async () => {
    vi.mocked(runQuestion).mockResolvedValue({
      fields: [],
      rows: [{ player: 'Lin', score: 30 }],
      truncated: false,
      completeness: 'DATABASE_QUERY',
      elapsedMs: 1,
    });
    vi.mocked(runPageQuery).mockResolvedValue({
      fields: [],
      rows: [{ team: 'Blue' }],
      truncated: false,
      completeness: 'DATABASE_QUERY',
      elapsedMs: 1,
    });
    renderPage(
      {
        version: 1,
        components: [
          {
            id: 'producer',
            title: '玩家',
            type: 'table',
            dataSource: { type: 'query', id: 1, version: 0 },
            columns: [{ key: 'player', label: '玩家' }],
            outputColumns: ['player'],
          },
          {
            id: 'consumer',
            title: '队伍',
            type: 'table',
            dataSource: {
              type: 'query',
              id: 2,
              version: 0,
              queryFilters: { account: { source: 'output', componentId: 'producer', key: 'player' } },
            },
            columns: [{ key: 'team', label: '队伍' }],
          },
        ],
      },
      { revision: 4 },
    );
    const select = await screen.findByRole('button', { name: '选择第 1 行' });
    expect(runPageQuery).not.toHaveBeenCalled();
    fireEvent.click(select);
    expect(await screen.findByRole('cell', { name: 'Blue' })).toBeTruthy();
    expect(runPageQuery).toHaveBeenCalledWith('/custom', 4, 'consumer', { account: 'Lin' }, expect.any(AbortSignal));
    expect(runQuestion).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole('button', { name: '清除行选择' }));
    expect(screen.queryByRole('cell', { name: 'Blue' })).toBeNull();
  });

  it('loads only the active tab and aborts the read when switching tabs', async () => {
    mockedReadModule.mockImplementation((key) =>
      key === 'slow' ? new Promise(() => undefined) : Promise.resolve({ online: 3 }),
    );
    renderPage({
      version: 1,
      components: [
        {
          id: 'tabs',
          type: 'container',
          title: '玩家工作台',
          containerMode: 'tabs',
          children: [
            { id: 'slow', type: 'stats', title: '进行中', dataSource: { type: 'module', moduleKey: 'slow' } },
            { id: 'quick', type: 'stats', title: '已完成', dataSource: { type: 'module', moduleKey: 'quick' } },
          ],
        },
      ],
    });
    const slow = screen.getByRole('tab', { name: '进行中' });
    expect(mockedReadModule).toHaveBeenCalledTimes(1);
    const signal = mockedReadModule.mock.calls[0][2];
    fireEvent.keyDown(slow, { key: 'ArrowRight' });
    expect(await screen.findByText('online')).toBeTruthy();
    expect(signal?.aborted).toBe(true);
    expect(screen.getByRole('tab', { name: '已完成' }).getAttribute('aria-selected')).toBe('true');
  });

  it('draws a pie only from safe nonnegative values and reports skipped precision', async () => {
    vi.mocked(runQuestion).mockResolvedValue({
      fields: [
        { name: 'team', type: 'STRING', nullable: false },
        { name: '__gm_metric_0', type: 'DECIMAL', nullable: false },
      ],
      rows: [
        { team: 'Blue', __gm_metric_0: '25' },
        { team: 'Green', __gm_metric_0: '75' },
        { team: 'Unsafe', __gm_metric_0: '9007199254740993.01' },
      ],
      truncated: false,
      completeness: 'COMPLETE',
      elapsedMs: 1,
    });
    renderPage({
      version: 1,
      components: [
        {
          id: 'chart',
          type: 'chart',
          title: '分布',
          dataSource: { type: 'query', id: 2, version: 0 },
          chart: { mode: 'pie', group: 'team', metric: '__gm_metric_0' },
          columns: [
            { key: 'team', label: '团队' },
            { key: '__gm_metric_0', label: '合计' },
          ],
        },
      ],
    });
    expect(await screen.findByRole('img', { name: '合计饼图' })).toBeTruthy();
    expect(screen.getByText(/Green · 75 · 75\.0%/)).toBeTruthy();
    expect(screen.getByText(/1 个值无法安全转换为数值/)).toBeTruthy();
    expect(screen.queryByText(/Unsafe/)).toBeNull();
  });

  it('clears dependent choices, cancels old reads and validates current form values before executing', async () => {
    const calls: { value: unknown; signal?: AbortSignal; resolve: (result: unknown) => void }[] = [];
    mockedReadModule.mockImplementation((module, parameters, signal) => {
      if (module === 'check') return Promise.resolve({ valid: parameters.value === 'ok' });
      return new Promise((resolve) => calls.push({ value: parameters.region, signal, resolve }));
    });
    mockedExecuteModule.mockResolvedValue({ data: { ok: true } } as any);
    renderPage({
      version: 1,
      components: [
        {
          id: 'form',
          type: 'form',
          dataSource: { type: 'module', moduleKey: 'submit' },
          fields: [
            { key: 'region', type: 'text', label: '地区' },
            {
              key: 'zone',
              type: 'select',
              label: '区服',
              required: true,
              remote: {
                options: {
                  moduleKey: 'zones',
                  parameter: 'region',
                  fromField: 'region',
                  path: 'items',
                  valueField: 'id',
                  labelField: 'name',
                },
              },
            },
            {
              key: 'account',
              type: 'text',
              label: '账号',
              required: true,
              remote: { validation: { moduleKey: 'check', parameter: 'value', path: 'valid' } },
            },
          ],
        },
      ],
    });
    const region = screen.getByLabelText('地区');
    fireEvent.change(region, { target: { value: 'EU' } });
    await waitFor(() => expect(calls).toHaveLength(1));
    fireEvent.change(region, { target: { value: 'NA' } });
    await waitFor(() => expect(calls).toHaveLength(2));
    expect(calls[0].signal?.aborted).toBe(true);
    await act(async () => {
      calls[0].resolve({ items: [{ id: 'eu', name: 'Old region' }] });
      calls[1].resolve({ items: [{ id: 'na', name: 'Current region' }] });
    });
    expect(screen.queryByRole('option', { name: 'Old region' })).toBeNull();
    fireEvent.change(screen.getByLabelText('区服'), { target: { value: 'na' } });
    fireEvent.change(screen.getByLabelText('账号'), { target: { value: 'invalid' } });
    fireEvent.click(screen.getByRole('button', { name: '提交' }));
    expect((await screen.findByRole('alert')).textContent).toBe('账号未通过远程校验');
    expect(mockedExecuteModule).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('账号'), { target: { value: 'ok' } });
    fireEvent.click(screen.getByRole('button', { name: '提交' }));
    await waitFor(() =>
      expect(mockedExecuteModule).toHaveBeenCalledWith(
        'submit',
        { region: 'NA', zone: 'na', account: 'ok' },
        expect.any(String),
        expect.any(AbortSignal),
      ),
    );
    fireEvent.change(region, { target: { value: 'AP' } });
    expect((screen.getByLabelText('区服') as HTMLSelectElement).value).toBe('');
  });

  it('previews an operation form before submitting and displays its approval status', async () => {
    const taskId = '9007199254740993';
    vi.mocked(previewCommand).mockResolvedValue({
      data: {
        valid: true,
        targetKind: 'PLAYER',
        targetCount: 1,
        riskLevel: 'HIGH',
        approvalRequired: true,
        errors: [],
        warnings: [],
      },
    });
    vi.mocked(submitCommand)
      .mockRejectedValueOnce(new Error('连接中断'))
      .mockResolvedValueOnce({
        data: { id: Number(taskId), idText: taskId, status: 'PENDING_APPROVAL' },
      });
    vi.mocked(getCommandTaskStatus).mockResolvedValue({ id: Number(taskId), idText: taskId, status: 'SUCCEEDED' });
    renderPage({
      version: 1,
      components: [
        {
          id: 'grant',
          type: 'form',
          dataSource: { type: 'command', commandKey: 'grant', commandName: '发放奖励', version: 1 },
          fields: [{ key: 'accountId', label: '账号', type: 'text', required: true }],
        },
      ],
    });
    fireEvent.change(screen.getByLabelText('账号'), { target: { value: 'p-1' } });
    fireEvent.click(screen.getByRole('button', { name: '提交' }));
    const confirm = await screen.findByRole('button', { name: '确认并申请审批' });
    expect(previewCommand).toHaveBeenCalledWith('grant', { accountId: 'p-1' }, 1, expect.any(AbortSignal));
    expect(submitCommand).not.toHaveBeenCalled();
    fireEvent.click(confirm);
    expect(await screen.findByRole('alert')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '重试提交' }));
    await screen.findByText(`任务 #${taskId} · 等待审批`);
    expect(screen.getByRole('link', { name: '命令中心' }).getAttribute('href')).toBe(`/commands?task=${taskId}`);
    expect(vi.mocked(submitCommand).mock.calls[0][2]).toEqual(vi.mocked(submitCommand).mock.calls[1][2]);
    fireEvent.click(screen.getByRole('button', { name: '刷新任务状态' }));
    await screen.findByText(`任务 #${taskId} · 已完成`);
    expect(getCommandTaskStatus).toHaveBeenCalledWith(taskId, expect.any(AbortSignal));
  });

  it('renders child components inside the published container', async () => {
    renderPage({
      version: 1,
      components: [
        {
          id: 'group',
          type: 'container',
          title: '玩家资料',
          childLayout: { columns: 2 },
          children: [{ id: 'note', type: 'text', content: '容器内部' }],
        },
      ],
    });
    const group = screen.getByRole('region', { name: '玩家资料' });
    expect(group.textContent).toContain('容器内部');
    expect(group.querySelector<HTMLElement>('.dynamic-layout')?.style.getPropertyValue('--layout-columns')).toBe('2');
  });

  it('keeps all visible children in cards and split layouts', () => {
    const items = ['甲', '乙', '丙'].map((title) => ({ id: title, type: 'text', content: title }));
    renderPage({
      version: 1,
      components: [
        { id: 'cards', type: 'container', containerMode: 'cards', title: '卡片', children: items },
        {
          id: 'split',
          type: 'container',
          containerMode: 'split',
          splitWidth: 'right-wide',
          title: '分栏',
          children: items.map((item) => ({ ...item, id: 'split-' + item.id })),
        },
      ],
    });
    const cards = screen.getByRole('region', { name: '卡片' });
    expect(cards.querySelectorAll('.page-container-cards .dynamic-grid-item')).toHaveLength(3);
    const split = within(screen.getByRole('region', { name: '分栏' }));
    expect(split.getByRole('group', { name: '左栏' }).textContent).toContain('甲');
    expect(split.getByRole('group', { name: '右栏' }).textContent).toContain('乙');
    expect(split.getByRole('group', { name: '右栏' }).textContent).toContain('丙');
  });

  it('shows zero progress and clears it when the same query returns a truncated result', async () => {
    const result = {
      fields: [],
      rows: [{ percent: '0.00', hidden: 'private' }],
      truncated: false,
      completeness: 'COMPLETE',
      elapsedMs: 1,
    };
    vi.mocked(runQuestion)
      .mockResolvedValueOnce(result)
      .mockResolvedValueOnce({ ...result, truncated: true });
    renderPage({
      version: 1,
      components: [
        {
          id: 'record',
          title: '任务',
          type: 'record',
          recordMode: 'progress',
          refreshable: true,
          dataSource: { type: 'query', id: 41, version: 0 },
          columns: [{ key: 'percent', label: '完成百分比' }],
        },
      ],
    });
    const progress = (await screen.findByRole('progressbar', { name: '完成百分比' })) as HTMLProgressElement;
    expect(progress.value).toBe(0);
    expect(screen.getByText('0.00%')).toBeTruthy();
    expect(screen.queryByText('private')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '刷新' }));
    expect(await screen.findByText('请缩小查询范围至一条记录')).toBeTruthy();
    expect(screen.queryByRole('progressbar')).toBeNull();
  });

  it('validates configured money scale and preserves exact decimal values in module submissions', async () => {
    mockedExecuteModule.mockResolvedValue({ data: {} } as any);
    renderPage({
      version: 1,
      components: [
        {
          type: 'form',
          id: 'submit',
          dataSource: { type: 'module', moduleKey: 'amounts' },
          fields: [
            { key: 'count', label: '个数', type: 'integer', required: true },
            { key: 'quantity', label: '精确值', type: 'decimal', required: true },
            { key: 'fee', label: '金额', type: 'money', decimalPlaces: 3, required: true },
          ],
        },
      ],
    });
    fireEvent.change(screen.getByLabelText('个数'), { target: { value: '9007199254740993' } });
    fireEvent.change(screen.getByLabelText('精确值'), { target: { value: '9007199254740993.0004' } });
    fireEvent.change(screen.getByLabelText('金额'), { target: { value: '12.3456' } });
    fireEvent.click(screen.getByRole('button', { name: '提交' }));
    expect(screen.getByText('个数需要有效整数')).toBeTruthy();
    expect(screen.getByText('金额最多支持 3 位小数')).toBeTruthy();
    expect(mockedExecuteModule).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('个数'), { target: { value: '3' } });
    fireEvent.change(screen.getByLabelText('金额'), { target: { value: '12.340' } });
    fireEvent.click(screen.getByRole('button', { name: '提交' }));
    await waitFor(() =>
      expect(mockedExecuteModule).toHaveBeenCalledWith(
        'amounts',
        { count: 3, quantity: '9007199254740993.0004', fee: '12.340' },
        expect.any(String),
        expect.any(AbortSignal),
      ),
    );
  });

  it('submits switch and choice values and applies list-driven visibility', async () => {
    mockedExecuteModule.mockResolvedValue({ data: {} } as any);
    renderPage({
      version: 1,
      components: [
        {
          type: 'form',
          id: 'choices',
          dataSource: { type: 'module', moduleKey: 'choices' },
          fields: [
            { key: 'active', label: '启用', type: 'switch' },
            { key: 'mode', label: '模式', type: 'radio', options: ['普通', '高级'], required: true },
            { key: 'groups', label: '分组', type: 'checkboxGroup', options: ['A', 'B'], required: true },
            { key: 'zones', label: '区域', type: 'multiSelect', options: ['北区', '南区'] },
            { key: 'notes', label: '说明', type: 'text', visibleWhen: { field: 'groups', op: 'in', value: ['B'] } },
          ],
        },
      ],
    });
    expect(screen.queryByLabelText('说明')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '提交' }));
    expect(screen.getByText('分组不能为空')).toBeTruthy();
    expect(mockedExecuteModule).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('switch', { name: '启用' }));
    fireEvent.click(screen.getByRole('radio', { name: '高级' }));
    fireEvent.click(screen.getByRole('checkbox', { name: 'B' }));
    fireEvent.click(screen.getByRole('checkbox', { name: 'A' }));
    fireEvent.change(screen.getByLabelText('说明'), { target: { value: '补充' } });
    const zones = screen.getByRole('listbox', { name: '区域' }) as HTMLSelectElement;
    zones.options[1].selected = true;
    fireEvent.change(zones);
    fireEvent.click(screen.getByRole('button', { name: '提交' }));
    await waitFor(() =>
      expect(mockedExecuteModule).toHaveBeenCalledWith(
        'choices',
        { active: true, mode: '高级', groups: ['A', 'B'], zones: ['南区'], notes: '补充' },
        expect.any(String),
        expect.any(AbortSignal),
      ),
    );
  });

  it('blocks incomplete or reversed ranges and submits the local calendar values unchanged', async () => {
    mockedExecuteModule.mockResolvedValue({ data: {} } as any);
    renderPage({
      version: 1,
      components: [
        {
          type: 'form',
          id: 'ranges',
          dataSource: { type: 'module', moduleKey: 'ranges' },
          fields: [{ key: 'interval', label: '活动时段', type: 'dateRange', rangeMode: 'datetime', required: true }],
        },
      ],
    });
    fireEvent.change(screen.getByLabelText('活动时段 开始'), { target: { value: '2026-11-20T10:30' } });
    fireEvent.click(screen.getByRole('button', { name: '提交' }));
    expect(screen.getByText('活动时段需要完整的开始和结束日期')).toBeTruthy();
    fireEvent.change(screen.getByLabelText('活动时段 结束'), { target: { value: '2026-11-20T10:00' } });
    fireEvent.click(screen.getByRole('button', { name: '提交' }));
    expect(screen.getByText('活动时段的结束日期不能早于开始日期')).toBeTruthy();
    expect(mockedExecuteModule).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('活动时段 结束'), { target: { value: '2026-11-20T11:30' } });
    fireEvent.click(screen.getByRole('button', { name: '提交' }));
    await waitFor(() =>
      expect(mockedExecuteModule).toHaveBeenCalledWith(
        'ranges',
        { interval: { from: '2026-11-20T10:30', to: '2026-11-20T11:30' } },
        expect.any(String),
        expect.any(AbortSignal),
      ),
    );
  });

  it('enables a command form only for a selected row and previews the selected target', async () => {
    vi.mocked(runQuestion).mockResolvedValue({
      fields: [],
      rows: [{ account: 'p-1' }, { account: 'p-2' }],
      truncated: false,
      completeness: 'COMPLETE',
      elapsedMs: 1,
    });
    vi.mocked(previewCommand).mockResolvedValue({
      data: {
        valid: true,
        targetKind: 'PLAYER',
        targetCount: 1,
        riskLevel: 'HIGH',
        approvalRequired: true,
        errors: [],
        warnings: [],
      },
    });
    renderPage({
      version: 1,
      components: [
        {
          id: 'players',
          type: 'table',
          dataSource: { type: 'query', id: 41, version: 0 },
          columns: [{ key: 'account', label: '账号' }],
          outputColumns: ['account'],
        },
        {
          id: 'command',
          type: 'form',
          dataSource: {
            type: 'command',
            commandKey: 'grant',
            version: 0,
            params: { accountId: { source: 'output', componentId: 'players', key: 'account' } },
          },
          fields: [{ key: 'reason', label: '理由', type: 'text' }],
        },
      ],
    });
    const submit = screen.getByRole('button', { name: '提交' }) as HTMLButtonElement;
    expect(submit.disabled).toBe(true);
    const row = await screen.findByRole('row', { name: /p-2/ });
    fireEvent.click(within(row).getByRole('button', { name: /选择第/ }));
    expect(submit.disabled).toBe(false);
    fireEvent.click(screen.getByRole('button', { name: '清除行选择' }));
    expect(submit.disabled).toBe(true);
    expect(previewCommand).not.toHaveBeenCalled();
    fireEvent.click(within(row).getByRole('button', { name: /选择第/ }));
    fireEvent.change(screen.getByLabelText('理由'), { target: { value: 'manual verification' } });
    fireEvent.click(submit);
    await waitFor(() =>
      expect(previewCommand).toHaveBeenCalledWith(
        'grant',
        { accountId: 'p-2', reason: 'manual verification' },
        0,
        expect.any(AbortSignal),
      ),
    );
    const confirm = (await screen.findByRole('button', { name: '确认并申请审批' })) as HTMLButtonElement;
    fireEvent.click(screen.getByRole('button', { name: '清除行选择' }));
    expect(confirm.disabled).toBe(true);
    expect(screen.getByText('操作目标已变更，请重新预览')).toBeTruthy();
    fireEvent.click(confirm);
    expect(submitCommand).not.toHaveBeenCalled();
  });

  it('binds selected table rows to arrays and invalidates a preview when the selection changes', async () => {
    const first = '0009007199254740995';
    vi.mocked(runQuestion).mockResolvedValue({
      fields: [],
      rows: [{ account: first }, { account: 'p-2' }, { account: null }],
      truncated: false,
      completeness: 'COMPLETE',
      elapsedMs: 1,
    });
    vi.mocked(previewCommand).mockResolvedValue({
      data: {
        valid: true,
        targetKind: 'PLAYER',
        targetCount: 2,
        riskLevel: 'HIGH',
        approvalRequired: true,
        errors: [],
        warnings: [],
      },
    });
    renderPage({
      version: 1,
      components: [
        {
          id: 'players',
          type: 'table',
          dataSource: { type: 'query', id: 41, version: 0 },
          columns: [{ key: 'account', label: '账号' }],
          outputColumns: ['account'],
          outputSelection: 'multiple',
          refreshable: true,
        },
        {
          id: 'command',
          type: 'form',
          dataSource: {
            type: 'command',
            commandKey: 'grant',
            version: 0,
            params: { targetPlayerIds: { source: 'output', componentId: 'players', key: 'account' } },
          },
          fields: [{ key: 'reason', label: '理由', type: 'text' }],
        },
      ],
    });
    const trigger = screen.getByRole('button', { name: '提交' }) as HTMLButtonElement;
    expect(trigger.disabled).toBe(true);
    const checkbox = (name: string) => screen.getByRole('checkbox', { name }) as HTMLInputElement;
    await screen.findByRole('checkbox', { name: '选择第 2 行' });
    expect(checkbox('选择第 3 行').disabled).toBe(true);
    fireEvent.click(checkbox('选择第 2 行'));
    fireEvent.click(checkbox('选择第 1 行'));
    expect(screen.getByText('已选 2 行')).toBeTruthy();
    fireEvent.click(trigger);
    await waitFor(() =>
      expect(previewCommand).toHaveBeenCalledWith(
        'grant',
        { targetPlayerIds: [first, 'p-2'] },
        0,
        expect.any(AbortSignal),
      ),
    );
    const confirm = (await screen.findByRole('button', { name: '确认并申请审批' })) as HTMLButtonElement;
    fireEvent.click(checkbox('选择第 2 行'));
    expect(confirm.disabled).toBe(true);
    expect(submitCommand).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: '刷新' }));
    await waitFor(() => expect(trigger.disabled).toBe(true));
    expect(checkbox('选择第 1 行').checked).toBe(false);
  });

  it('repeats typed child fields, validates each row, and retains the remaining row when another is removed', async () => {
    mockedExecuteModule.mockResolvedValue({ data: {} } as any);
    renderPage({
      version: 1,
      components: [
        {
          id: 'repeatable',
          type: 'form',
          dataSource: { type: 'module', moduleKey: 'repeatable' },
          fields: [
            {
              key: 'items',
              label: '道具明细',
              type: 'repeatable',
              required: true,
              maxItems: 2,
              itemFields: [
                { key: 'item', label: '道具', type: 'select', options: ['gold', 'coin'], required: true },
                { key: 'amount', label: '数量', type: 'integer', required: true },
              ],
            },
          ],
        },
      ],
    });
    const add = screen.getByRole('button', { name: '添加明细' }) as HTMLButtonElement;
    fireEvent.click(add);
    fireEvent.click(add);
    expect(add.disabled).toBe(true);
    const submit = screen.getByRole('button', { name: '提交' });
    fireEvent.click(submit);
    expect(screen.getByText('道具明细第 1 行 道具不能为空')).toBeTruthy();
    expect(mockedExecuteModule).not.toHaveBeenCalled();

    const second = within(screen.getByRole('group', { name: '第 2 行' }));
    fireEvent.change(second.getByLabelText('道具'), { target: { value: 'coin' } });
    fireEvent.change(second.getByLabelText('数量'), { target: { value: '3' } });
    fireEvent.click(screen.getByRole('button', { name: '删除第 1 行' }));
    expect(add.disabled).toBe(false);
    fireEvent.click(submit);
    await waitFor(() =>
      expect(mockedExecuteModule).toHaveBeenCalledWith(
        'repeatable',
        { items: [{ item: 'coin', amount: 3 }] },
        expect.any(String),
        expect.any(AbortSignal),
      ),
    );
  });

  it('sorts, filters and pages the visible fields of a loaded table', async () => {
    mockedReadModule.mockResolvedValue({
      items: [
        { name: 'Lin', score: '10.000', hidden: 'unlisted' },
        { name: 'Ada', score: '-9007199254740993.02' },
        { name: 'Hao', score: '-9007199254740993.01' },
      ],
    });
    renderPage({
      version: 1,
      components: [
        {
          id: 'ranking',
          type: 'table',
          title: '排名',
          pagination: true,
          pageSize: 1,
          filterable: true,
          sortable: true,
          dataSource: { type: 'module', moduleKey: 'players' },
          dataPath: 'items',
          columns: [
            { key: 'name', label: '玩家' },
            { key: 'score', label: '分数', format: 'number' },
          ],
        },
      ],
    });
    await screen.findByRole('cell', { name: 'Lin' });
    fireEvent.click(screen.getByRole('button', { name: '分数' }));
    expect(screen.getByRole('cell', { name: 'Ada' })).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '下一页' }));
    expect(screen.getByRole('cell', { name: 'Hao' })).toBeTruthy();
    fireEvent.change(screen.getByRole('searchbox', { name: '筛选排名' }), { target: { value: 'unlisted' } });
    expect(screen.getByText('没有匹配的结果')).toBeTruthy();
    fireEvent.change(screen.getByRole('searchbox', { name: '筛选排名' }), { target: { value: 'Lin' } });
    expect(screen.getByRole('cell', { name: 'Lin' })).toBeTruthy();
  });
});
