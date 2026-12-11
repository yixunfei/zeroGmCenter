import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { PageAdmin } from './PageAdmin';
import { NoticeProvider } from '../notifications';
import { questionCatalog } from '../dataPlatform/questions/api';
import { listCommandDefinitions, type CommandDefinition } from '../enterpriseApi';
import {
  getPageRelease,
  getPageRevisionChanges,
  listAdmin,
  listPageRevisions,
  saveAdmin,
  submitPageRelease,
  type PageDefinition,
} from '../adminApi';

vi.mock('../adminApi', () => ({
  deleteAdmin: vi.fn(),
  listAdmin: vi.fn(),
  submitPageRelease: vi.fn(),
  getPageRelease: vi.fn(),
  listPageRevisions: vi.fn(),
  getPageRevisionChanges: vi.fn(),
  saveAdmin: vi.fn(),
  toggleAdmin: vi.fn(),
}));

vi.mock('../auth', () => ({ useAuth: () => ({ user: { role: 'ADMIN' } }), hasPermission: () => true }));
vi.mock('../scope', () => ({ useScope: () => ({ gameId: 12 }) }));
vi.mock('../dataPlatform/questions/api', () => ({ questionCatalog: vi.fn() }));
vi.mock('../enterpriseApi', () => ({ listCommandDefinitions: vi.fn() }));

const mockedListAdmin = vi.mocked(listAdmin);
const mockedSaveAdmin = vi.mocked(saveAdmin);
const page: PageDefinition = {
  id: 8,
  version: 5,
  activeRevision: 2,
  draftRevision: 3,
  enabled: true,
  published: true,
  pageKey: 'players',
  moduleKey: 'players',
  name: '玩家概览',
  route: '/custom/players',
  configJson: JSON.stringify({ version: 1, components: [{ id: 'text', type: 'text', content: '之前的文案' }] }),
};

afterEach(() => cleanup());

beforeEach(() => {
  vi.resetAllMocks();
  mockedListAdmin.mockResolvedValue([]);
  mockedSaveAdmin.mockImplementation(async (_resource, values) => ({
    data: { ...page, ...values, version: typeof values.version === 'number' ? values.version + 1 : 1 },
  }));
});

function renderAdmin() {
  return render(
    <NoticeProvider>
      <PageAdmin />
    </NoticeProvider>,
  );
}

describe('PageAdmin low-code builder', () => {
  it('adds, reorders, duplicates and deletes components without JSON', async () => {
    renderAdmin();

    fireEvent.click(await screen.findByRole('button', { name: /统计卡片/ }));
    fireEvent.click(screen.getByRole('button', { name: /数据表格/ }));
    expect(screen.getByText(/3 个组件/)).toBeTruthy();

    const canvas = screen.getByLabelText('页面画布');
    let rows = canvas.querySelectorAll('.canvas-component');
    expect(rows).toHaveLength(3);

    fireEvent.click(rows[1].querySelector('button[aria-label="下移"]')!);
    rows = canvas.querySelectorAll('.canvas-component');
    expect(rows[1].querySelector('b')!.textContent).toContain('数据表格');

    fireEvent.click(rows[1].querySelector('button[aria-label="复制"]')!);
    expect(canvas.querySelectorAll('.canvas-component')).toHaveLength(4);

    fireEvent.click(canvas.querySelectorAll('.canvas-component')[3].querySelector('button[aria-label="删除"]')!);
    expect(canvas.querySelectorAll('.canvas-component')).toHaveLength(3);
  });

  it('edits breakpoint layout and reflects it on the canvas', async () => {
    renderAdmin();
    fireEvent.click(await screen.findByRole('button', { name: /数据表格/ }));

    fireEvent.change(screen.getByLabelText('移动列数'), { target: { value: '2' } });
    fireEvent.click(screen.getByRole('button', { name: '移动' }));

    const item = screen.getByLabelText('页面画布').querySelector('.canvas-component') as HTMLElement;
    expect(item.style.gridColumn).toBe('span 2');
  });

  it('moves components across containers and undoes and redoes the move', async () => {
    renderAdmin();
    const palette = within(screen.getByText('添加组件').closest('aside')!);
    fireEvent.click(await palette.findByRole('button', { name: '添加容器' }));
    fireEvent.change(screen.getByLabelText('组件标题'), { target: { value: '玩家详情容器' } });
    fireEvent.click(palette.getByRole('button', { name: '添加说明文本' }));
    fireEvent.change(screen.getByLabelText('说明内容'), { target: { value: '容器内文案' } });
    const container = within(screen.getByRole('region', { name: '玩家详情容器的子组件' }));
    expect(container.getByText('容器内文案')).toBeTruthy();
    fireEvent.change(screen.getByLabelText('移动到'), { target: { value: '' } });
    expect(container.queryByText('容器内文案')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '撤销' }));
    expect(container.getByText('容器内文案')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '重做' }));
    expect(container.queryByText('容器内文案')).toBeNull();
    expect(screen.getByRole('list', { name: '组件树' }).querySelectorAll('li')).toHaveLength(3);
  });

  it('saves a validated page without requiring the advanced JSON editor', async () => {
    renderAdmin();
    fireEvent.change(await screen.findByPlaceholderText('player-overview'), { target: { value: 'player-overview' } });
    fireEvent.change(screen.getByPlaceholderText('玩家概览'), { target: { value: '玩家概览' } });
    fireEvent.change(screen.getByPlaceholderText('players'), { target: { value: 'players' } });
    fireEvent.change(screen.getByPlaceholderText('/custom/players'), { target: { value: '/custom/players' } });

    fireEvent.click(screen.getByRole('button', { name: /保存草稿/ }));
    await waitFor(() => expect(mockedSaveAdmin).toHaveBeenCalled());
    const [resource, payload] = mockedSaveAdmin.mock.calls[0];
    expect(resource).toBe('pages');
    expect(String((payload as any).configJson)).toContain('"version": 1');
  });

  it('blocks saving while schema validation fails', async () => {
    renderAdmin();
    fireEvent.click(await screen.findByRole('button', { name: /数据表格/ }));
    const save = screen.getByRole('button', { name: /保存草稿/ }) as HTMLButtonElement;
    expect(save.disabled).toBe(true);
    expect(screen.getByText(/保存前需要修正/)).toBeTruthy();
  });

  it('saves the current advanced JSON with the version that was opened', async () => {
    mockedListAdmin.mockResolvedValue([page]);
    renderAdmin();
    fireEvent.click(await screen.findByRole('button', { name: '编辑' }));
    fireEvent.click(screen.getByRole('button', { name: '高级 JSON' }));
    const editor = screen.getByLabelText('页面配置 JSON');
    fireEvent.change(editor, { target: { value: '{' } });
    expect((screen.getByRole('button', { name: '保存草稿' }) as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(editor, { target: { value: page.configJson.replace('之前的文案', '这次修改的文案') } });
    fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
    await waitFor(() =>
      expect(mockedSaveAdmin).toHaveBeenCalledWith(
        'pages',
        expect.objectContaining({
          version: 5,
          configJson: expect.stringContaining('这次修改的文案'),
        }),
        8,
        expect.any(AbortSignal),
      ),
    );
  });

  it('autosaves only changes to an existing draft and uses the new version for the next edit', async () => {
    mockedListAdmin.mockResolvedValue([page]);
    renderAdmin();
    fireEvent.click(await screen.findByRole('button', { name: '编辑' }));
    expect(mockedSaveAdmin).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('页面名称'), { target: { value: '自动保存一' } });
    await waitFor(() => expect(mockedSaveAdmin).toHaveBeenCalledTimes(1), { timeout: 2500 });
    expect(mockedSaveAdmin.mock.calls[0][1]).toMatchObject({ name: '自动保存一', version: 5 });
    await screen.findByText('草稿已保存');
    fireEvent.change(screen.getByLabelText('页面名称'), { target: { value: '自动保存二' } });
    await waitFor(() => expect(mockedSaveAdmin).toHaveBeenCalledTimes(2), { timeout: 2500 });
    expect(mockedSaveAdmin.mock.calls[1][1]).toMatchObject({ name: '自动保存二', version: 6 });
  });

  it('keeps the local edit on a stale draft and reloads the server version on request', async () => {
    mockedListAdmin.mockResolvedValueOnce([page]).mockResolvedValue([{ ...page, name: '另一会话的草稿', version: 6 }]);
    mockedSaveAdmin.mockRejectedValue(Object.assign(new Error('页面草稿已变更，请重新读取'), { status: 409 }));
    renderAdmin();
    fireEvent.click(await screen.findByRole('button', { name: '编辑' }));
    fireEvent.change(screen.getByLabelText('页面名称'), { target: { value: '保留本地编辑' } });
    fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
    expect(await screen.findByRole('alert')).toBeTruthy();
    expect((screen.getByLabelText('页面名称') as HTMLInputElement).value).toBe('保留本地编辑');
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(true);
    try {
      fireEvent.click(screen.getByRole('button', { name: '读取服务端草稿' }));
      await screen.findByDisplayValue('另一会话的草稿');
      expect(mockedSaveAdmin).toHaveBeenCalledTimes(1);
    } finally {
      confirm.mockRestore();
    }
  });

  it('publishes a newer draft and waits for the worker result', async () => {
    mockedListAdmin.mockResolvedValueOnce([page]).mockResolvedValue([{ ...page, activeRevision: 4, draftRevision: 4 }]);
    vi.mocked(submitPageRelease).mockResolvedValue({ id: 21, status: 'QUEUED' });
    vi.mocked(getPageRelease).mockResolvedValue({ id: 21, status: 'SUCCEEDED' });
    renderAdmin();
    const publish = (await screen.findByRole('button', { name: '发布' })) as HTMLButtonElement;
    expect(publish.disabled).toBe(false);
    fireEvent.click(publish);
    await screen.findByText(/发布处理中/);
    expect(screen.queryByText('页面已发布')).toBeNull();
    await screen.findByText('页面已发布');
    expect(submitPageRelease).toHaveBeenCalledWith(page, expect.any(String), undefined, expect.any(AbortSignal));
    await waitFor(() => expect(publish.disabled).toBe(true));
  });

  it('compares saved versions and asks for confirmation before rollback', async () => {
    mockedListAdmin.mockResolvedValue([page]);
    vi.mocked(listPageRevisions).mockResolvedValue([
      { revision: 3, stage: 'DRAFT', createdAt: '2026-11-13T00:00:00Z' },
      { revision: 2, stage: 'PUBLISHED', createdAt: '2026-11-13T00:00:00Z' },
    ]);
    vi.mocked(getPageRevisionChanges).mockResolvedValue({ name: { from: '已发布', to: '新草稿' } });
    vi.mocked(submitPageRelease).mockResolvedValue({
      id: 23,
      status: 'FAILED',
      lastError: '页面草稿已变更，请重新读取',
    });
    renderAdmin();
    fireEvent.click(await screen.findByRole('button', { name: '版本历史' }));
    const history = within(screen.getByRole('region', { name: '玩家概览的版本历史' }));
    await history.findByText('当前发布');
    fireEvent.click(history.getByRole('button', { name: '比较' }));
    await history.findByRole('table', { name: '版本差异' });
    expect(history.getByText('新草稿')).toBeTruthy();
    fireEvent.click(history.getByRole('button', { name: '回滚到版本 2' }));
    expect(submitPageRelease).not.toHaveBeenCalled();
    fireEvent.click(history.getByRole('button', { name: '确认回滚' }));
    await screen.findByText('页面草稿已变更，请重新读取');
    expect(submitPageRelease).toHaveBeenCalledWith(page, expect.any(String), 2, expect.any(AbortSignal));
    expect(screen.queryByText('页面已回滚')).toBeNull();
  });

  it('builds a saved-query table by selecting a query and its logical fields', async () => {
    vi.mocked(questionCatalog).mockResolvedValue({
      items: [{ id: 35, version: 4, name: '玩家名单', definition: { fields: ['player', 'score'] } } as any],
      page: 0,
      hasMore: false,
    });
    renderAdmin();
    fireEvent.change(await screen.findByPlaceholderText('player-overview'), { target: { value: 'query-page' } });
    fireEvent.change(screen.getByPlaceholderText('玩家概览'), { target: { value: '查询页面' } });
    fireEvent.change(screen.getByPlaceholderText('players'), { target: { value: 'players' } });
    fireEvent.change(screen.getByPlaceholderText('/custom/players'), { target: { value: '/custom/queries' } });
    fireEvent.click(screen.getByRole('button', { name: /数据表格/ }));
    fireEvent.change(screen.getByLabelText('数据来源'), { target: { value: 'query' } });
    await screen.findByRole('option', { name: '玩家名单 · 版本 4' });
    fireEvent.change(screen.getByLabelText('保存的查询'), { target: { value: '35:4' } });
    fireEvent.click(screen.getByRole('checkbox', { name: 'score' }));
    fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
    await waitFor(() => expect(mockedSaveAdmin).toHaveBeenCalled());
    const config = JSON.parse(String(mockedSaveAdmin.mock.calls[0][1].configJson));
    expect(config.components[1]).toMatchObject({
      dataSource: { type: 'query', id: 35, version: 4 },
      columns: [{ key: 'player', label: 'player' }],
    });
  });

  it('creates operation form fields from a selected published command', async () => {
    vi.mocked(listCommandDefinitions).mockResolvedValue([
      {
        id: 8,
        commandKey: 'reward',
        name: '发奖励',
        status: 'PUBLISHED',
        version: 2,
        inputSchemaJson: JSON.stringify({
          required: ['accountId'],
          properties: { accountId: { type: 'string', title: '玩家账号' } },
        }),
      } as CommandDefinition,
    ]);
    renderAdmin();
    fireEvent.change(await screen.findByPlaceholderText('player-overview'), { target: { value: 'reward-page' } });
    fireEvent.change(screen.getByPlaceholderText('玩家概览'), { target: { value: '发奖页' } });
    fireEvent.change(screen.getByPlaceholderText('players'), { target: { value: 'rewards' } });
    fireEvent.change(screen.getByPlaceholderText('/custom/players'), { target: { value: '/custom/rewards' } });
    fireEvent.click(screen.getByRole('button', { name: /操作表单/ }));
    fireEvent.change(screen.getByLabelText('数据来源'), { target: { value: 'command' } });
    await screen.findByRole('option', { name: '发奖励 · 版本 2' });
    fireEvent.change(screen.getByLabelText('已发布命令'), { target: { value: 'reward:2' } });
    fireEvent.click(screen.getByRole('button', { name: '保存草稿' }));
    await waitFor(() => expect(mockedSaveAdmin).toHaveBeenCalled());
    const config = JSON.parse(String(mockedSaveAdmin.mock.calls[0][1].configJson));
    expect(config.components[1]).toMatchObject({
      dataSource: { type: 'command', commandKey: 'reward', version: 2 },
      fields: [{ key: 'accountId', label: '玩家账号', required: true, type: 'text' }],
    });
  });
});
