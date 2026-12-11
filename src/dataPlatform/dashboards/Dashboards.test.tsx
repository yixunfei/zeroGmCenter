import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { DashboardView } from './DashboardView';
import { DashboardsPanel } from './DashboardsPanel';
import * as api from './api';
import * as questionApi from '../questions/api';
import { questionFixture, resultFixture } from '../questions/questionFixtures';
import type { CardResult, CardView, Dashboard } from './types';

vi.mock('./api', () => ({
  dashboardCatalog: vi.fn(),
  getDashboard: vi.fn(),
  saveDashboard: vi.fn(),
  deleteDashboard: vi.fn(),
  refreshDashboard: vi.fn(),
  drilldownDashboardCard: vi.fn(),
  revalidateDashboardCard: vi.fn(),
  questionReferences: vi.fn(),
}));
vi.mock('../questions/api', () => ({
  questionCatalog: vi.fn(),
  getQuestion: vi.fn(),
  questionTeams: vi.fn(),
}));
// Chart internals are covered by ResultCharts' own tests; only the per-card wiring matters here.
vi.mock('../questions/ResultCharts', () => ({
  ResultCharts: ({
    result,
    onDetails,
  }: {
    result: { rows: unknown[] };
    onDetails?: (group: Record<string, unknown>) => void;
  }) => (
    <>
      <p>chart:{result.rows.length}</p>
      {onDetails && <button onClick={() => onDetails({ name: null })}>查看分组明细</button>}
    </>
  ),
}));
vi.mock('../../scope', () => ({ useScope: vi.fn(() => ({ gameId: 1, environmentId: 2 })) }));
vi.mock('../../notifications', () => ({ useNotice: () => ({ success: vi.fn() }) }));

const okCard: CardView = {
  id: 1,
  position: 0,
  state: 'READABLE',
  title: '注册趋势',
  questionId: 12,
  questionVersion: 2,
  questionName: '活跃玩家',
  visualization: { view: 'table', group: null, metric: null },
  params: null,
  latestVersion: 2,
};
const forbiddenCard: CardView = {
  id: 2,
  position: 1,
  state: 'FORBIDDEN',
  title: null,
  questionId: null,
  questionVersion: null,
  questionName: null,
  visualization: null,
  params: null,
  latestVersion: null,
};
const boardDetail: Dashboard = {
  id: 5,
  gameId: 1,
  name: '运营看板',
  description: '每日指标',
  owner: 'operator',
  visibility: 'PROJECT',
  teamId: null,
  version: 4,
  editable: true,
  cards: [okCard],
  updatedAt: '2026-09-18T00:00:00Z',
};
const okResult: CardResult = {
  cardId: 1,
  position: 0,
  status: 'OK',
  result: resultFixture,
  reason: null,
  latestVersion: 2,
};
const groupedResult: CardResult = {
  ...okResult,
  result: {
    ...resultFixture,
    receipt: {
      fetchedAt: '2026-12-10T06:00:00Z',
      origin: 'SOURCE',
      approximateMetrics: false,
      drilldown: true,
      drilldownToken: 'card-statistics-receipt',
    },
  },
};
const catalogBoard: Dashboard = { ...boardDetail, cards: null };
const otherBoard = { ...boardDetail, id: 6, name: '另一份看板', version: 8 };

async function editBoard(name: string) {
  fireEvent.click(await screen.findByRole('button', { name: new RegExp(name) }));
  fireEvent.click(await screen.findByRole('button', { name: '编辑看板' }));
  await screen.findByDisplayValue(name);
}

beforeEach(() => {
  vi.mocked(api.dashboardCatalog).mockResolvedValue({ items: [catalogBoard], page: 0, hasMore: false });
  vi.mocked(api.getDashboard).mockResolvedValue(boardDetail);
  vi.mocked(api.refreshDashboard).mockResolvedValue({ gameId: 1, version: 4, cards: [okResult] });
  vi.mocked(questionApi.questionCatalog).mockResolvedValue({ items: [questionFixture], page: 0, hasMore: false });
  vi.mocked(questionApi.getQuestion).mockResolvedValue(questionFixture);
  vi.mocked(questionApi.questionTeams).mockResolvedValue([]);
});
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

describe('DashboardsPanel', () => {
  it('restores a saved board for a new session and refreshes cards independently', async () => {
    render(<DashboardsPanel />);
    fireEvent.click(await screen.findByRole('button', { name: /运营看板/ }));
    expect(await screen.findByRole('heading', { name: '运营看板' })).toBeTruthy();
    expect(screen.getByText('注册趋势')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '刷新看板卡片' }));
    expect(await screen.findByText(/已按服务器并发上限刷新 1 张卡片/)).toBeTruthy();
    expect(await screen.findByText('chart:1')).toBeTruthy();
    expect(screen.getByText('正常')).toBeTruthy();
  });

  it('shows an empty state instead of the directory when no game is selected', async () => {
    const { useScope } = await import('../../scope');
    vi.mocked(useScope).mockReturnValueOnce({
      gameId: undefined,
      environmentId: undefined,
      games: [],
      environments: [],
      loading: false,
      setGameId: () => {},
      setEnvironmentId: () => {},
      refresh: () => Promise.resolve(),
    });
    render(<DashboardsPanel />);
    expect(await screen.findByText('选择要查看的游戏')).toBeTruthy();
    expect(screen.queryByRole('button', { name: '新建看板' })).toBeNull();
  });

  it('creates a board from picked questions and posts the assembled form', async () => {
    vi.mocked(api.saveDashboard).mockResolvedValue({ ...boardDetail, id: 7, name: '运营看板' });
    render(<DashboardsPanel />);
    fireEvent.click(await screen.findByRole('button', { name: '新建看板' }));
    fireEvent.change(await screen.findByLabelText('选择要添加的查询'), { target: { value: '12' } });
    fireEvent.click(screen.getByRole('button', { name: '添加卡片' }));
    expect(await screen.findByLabelText('卡片标题 1')).toBeTruthy();
    fireEvent.change(screen.getByLabelText('看板名称'), { target: { value: '运营看板' } });
    fireEvent.click(screen.getByRole('button', { name: '保存看板' }));
    await waitFor(() =>
      expect(api.saveDashboard).toHaveBeenCalledWith(
        expect.objectContaining({
          name: '运营看板',
          gameId: 1,
          version: 0,
          cards: [expect.objectContaining({ title: '活跃玩家', questionId: 12, params: null })],
        }),
        undefined,
      ),
    );
  });

  it.each(['save', 'delete'] as const)('keeps a different draft while a previous %s completes', async (operation) => {
    vi.mocked(api.dashboardCatalog).mockResolvedValue({
      items: [catalogBoard, { ...otherBoard, cards: null }],
      page: 0,
      hasMore: false,
    });
    vi.mocked(api.getDashboard).mockImplementation(async (id) => (id === otherBoard.id ? otherBoard : boardDetail));
    let complete = () => {};
    if (operation === 'save') {
      vi.mocked(api.saveDashboard).mockImplementation(
        () =>
          new Promise((resolve) => {
            complete = () => resolve(boardDetail);
          }),
      );
    } else {
      vi.mocked(api.deleteDashboard).mockImplementation(
        () =>
          new Promise((resolve) => {
            complete = () => resolve();
          }),
      );
    }
    render(<DashboardsPanel />);
    await editBoard(boardDetail.name);
    if (operation === 'save') {
      fireEvent.click(screen.getByRole('button', { name: '保存看板' }));
      expect(api.saveDashboard).toHaveBeenCalledTimes(1);
    } else {
      fireEvent.click(screen.getByRole('button', { name: '删除看板' }));
      fireEvent.click(screen.getByRole('button', { name: '确认删除看板' }));
      expect(api.deleteDashboard).toHaveBeenCalledTimes(1);
    }
    await editBoard(otherBoard.name);
    fireEvent.change(screen.getByLabelText('看板名称'), { target: { value: '正在编辑的另一份草稿' } });
    await act(async () => complete());
    await waitFor(() => expect(api.dashboardCatalog).toHaveBeenCalledTimes(2));
    expect(screen.getByDisplayValue('正在编辑的另一份草稿')).toBeTruthy();
    expect(screen.getByLabelText('卡片标题 1')).toBeTruthy();
  });

  it('keeps the draft open during a directory refresh', async () => {
    render(<DashboardsPanel />);
    await editBoard(boardDetail.name);
    fireEvent.change(screen.getByLabelText('看板名称'), { target: { value: '未提交名称' } });
    fireEvent.change(screen.getByLabelText('卡片标题 1'), { target: { value: '未提交卡片' } });
    fireEvent.click(screen.getByRole('button', { name: '刷新看板目录' }));
    await waitFor(() => expect(api.dashboardCatalog).toHaveBeenCalledTimes(2));
    await screen.findByRole('button', { name: /运营看板/ });
    expect(screen.getByDisplayValue('未提交名称')).toBeTruthy();
    expect(screen.getByDisplayValue('未提交卡片')).toBeTruthy();
    expect(api.getDashboard).toHaveBeenCalledTimes(2);
  });

  it('keeps a rejected draft until the user explicitly reloads a new version', async () => {
    vi.mocked(api.saveDashboard).mockRejectedValueOnce(
      Object.assign(new Error('保存的看板已被修改，请刷新后重试'), { status: 409, code: 'INVALID_STATE' }),
    );
    render(<DashboardsPanel />);
    await editBoard(boardDetail.name);
    fireEvent.change(screen.getByLabelText('看板名称'), { target: { value: '旧版本草稿' } });
    fireEvent.click(screen.getByRole('button', { name: '保存看板' }));
    await screen.findByText('保存的看板已被修改，请刷新后重试');
    expect(screen.getByDisplayValue('旧版本草稿')).toBeTruthy();
    expect((screen.getByRole('button', { name: '保存看板' }) as HTMLButtonElement).disabled).toBe(true);
    vi.mocked(api.getDashboard)
      .mockRejectedValueOnce(new Error('加载失败'))
      .mockResolvedValue({ ...boardDetail, name: '最新版', version: 5 });
    fireEvent.click(screen.getByRole('button', { name: '放弃草稿并加载最新版本' }));
    await screen.findByText('加载失败');
    expect(screen.getByDisplayValue('旧版本草稿')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '重试' }));
    await screen.findByDisplayValue('最新版');
    vi.mocked(api.saveDashboard).mockResolvedValueOnce({ ...boardDetail, name: '最新版', version: 6 });
    fireEvent.click(screen.getByRole('button', { name: '保存看板' }));
    expect(api.saveDashboard).toHaveBeenNthCalledWith(
      1,
      expect.objectContaining({ name: '旧版本草稿', version: 4 }),
      5,
    );
    expect(api.saveDashboard).toHaveBeenNthCalledWith(2, expect.objectContaining({ name: '最新版', version: 5 }), 5);
  });
});

describe('DashboardView per-card isolation', () => {
  it('opens a card group using the board version, raw group key and statistics receipt', async () => {
    vi.mocked(api.refreshDashboard).mockResolvedValue({ gameId: 1, version: 4, cards: [groupedResult] });
    vi.mocked(api.drilldownDashboardCard).mockResolvedValue({
      ...resultFixture,
      rows: [{ name: '该分组的玩家', level: 20 }],
    });
    render(<DashboardView id={5} gameId={1} onEdit={() => {}} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: '刷新看板卡片' }));
    fireEvent.click(await screen.findByRole('button', { name: '查看分组明细' }));
    expect(await screen.findByText('该分组的玩家')).toBeTruthy();
    expect(api.drilldownDashboardCard).toHaveBeenCalledWith(
      5,
      1,
      4,
      { name: null },
      expect.any(AbortSignal),
      'card-statistics-receipt',
    );
    fireEvent.click(screen.getByRole('button', { name: '关闭明细' }));
    expect(screen.queryByText('该分组的玩家')).toBeNull();
    expect(screen.getByText('chart:1')).toBeTruthy();
  });

  it('hides a revoked card without discarding another card’s refreshed results', async () => {
    const neighbour = { ...okCard, id: 2, title: '可读的相邻卡片' };
    vi.mocked(api.getDashboard).mockResolvedValue({ ...boardDetail, cards: [okCard, neighbour] });
    vi.mocked(api.refreshDashboard).mockResolvedValue({
      gameId: 1,
      version: 4,
      cards: [groupedResult, { ...okResult, cardId: 2 }],
    });
    vi.mocked(api.drilldownDashboardCard).mockRejectedValueOnce(
      Object.assign(new Error('已撤销分组明细权限'), { status: 403 }),
    );
    const changed = vi.fn();
    render(<DashboardView id={5} gameId={1} onEdit={() => {}} onChanged={changed} />);
    fireEvent.click(await screen.findByRole('button', { name: '刷新看板卡片' }));
    fireEvent.click(await screen.findByRole('button', { name: '查看分组明细' }));
    expect(await screen.findByText('已撤销分组明细权限')).toBeTruthy();
    expect(screen.queryByText('注册趋势')).toBeNull();
    expect(screen.queryByRole('region', { name: '分组明细' })).toBeNull();
    expect(screen.getByText('可读的相邻卡片')).toBeTruthy();
    expect(screen.getAllByText('chart:1')).toHaveLength(1);
    expect(changed).toHaveBeenCalledTimes(1);
  });

  it('waits for matching board details before showing results from another version', async () => {
    let complete = () => {};
    const newer = { ...boardDetail, version: 5, cards: [{ ...okCard, title: '服务器新版卡片' }] };
    vi.mocked(api.getDashboard)
      .mockResolvedValueOnce(boardDetail)
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            complete = () => resolve(newer);
          }),
      );
    vi.mocked(api.refreshDashboard).mockResolvedValue({ gameId: 1, version: 5, cards: [okResult] });
    render(<DashboardView id={5} gameId={1} onEdit={() => {}} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: '刷新看板卡片' }));
    await act(async () => {});
    expect(screen.queryByText('chart:1')).toBeNull();
    expect(api.getDashboard).toHaveBeenCalledTimes(2);
    await act(async () => complete());
    expect(await screen.findByText('服务器新版卡片')).toBeTruthy();
    expect(screen.getByText('chart:1')).toBeTruthy();
  });

  it('discards the result when the board has advanced again before its details arrive', async () => {
    vi.mocked(api.getDashboard)
      .mockResolvedValueOnce(boardDetail)
      .mockResolvedValue({ ...boardDetail, version: 6, name: '第六版看板' });
    vi.mocked(api.refreshDashboard)
      .mockResolvedValueOnce({ gameId: 1, version: 5, cards: [okResult] })
      .mockResolvedValue({ gameId: 1, version: 6, cards: [okResult] });
    render(<DashboardView id={5} gameId={1} onEdit={() => {}} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: '刷新看板卡片' }));
    expect(await screen.findByRole('heading', { name: '第六版看板' })).toBeTruthy();
    expect(screen.getByRole('alert').textContent).toContain('看板已更新');
    expect(screen.queryByText('chart:1')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '重试' }));
    expect(await screen.findByText('chart:1')).toBeTruthy();
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('reloads details after a board-change response and lets the user retry without old results', async () => {
    vi.mocked(api.getDashboard)
      .mockResolvedValueOnce(boardDetail)
      .mockResolvedValue({ ...boardDetail, version: 5, name: '已更新看板' });
    vi.mocked(api.refreshDashboard)
      .mockRejectedValueOnce(Object.assign(new Error('看板已更新'), { status: 409, code: 'DASHBOARD_CHANGED' }))
      .mockResolvedValue({ gameId: 1, version: 5, cards: [okResult] });
    const changed = vi.fn();
    render(<DashboardView id={5} gameId={1} onEdit={() => {}} onChanged={changed} />);
    fireEvent.click(await screen.findByRole('button', { name: '刷新看板卡片' }));
    expect(await screen.findByRole('heading', { name: '已更新看板' })).toBeTruthy();
    expect(changed).toHaveBeenCalledOnce();
    expect(screen.getByRole('alert').textContent).toContain('看板已更新');
    expect(screen.queryByText('chart:1')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '重试' }));
    expect(await screen.findByText('chart:1')).toBeTruthy();
  });

  it('shows a withheld placeholder for unreadable cards without leaking their fields', async () => {
    vi.mocked(api.getDashboard).mockResolvedValue({ ...boardDetail, cards: [okCard, forbiddenCard] });
    render(<DashboardsPanel />);
    fireEvent.click(await screen.findByRole('button', { name: /运营看板/ }));
    expect(await screen.findByText('无权访问的卡片')).toBeTruthy();
    expect(screen.getByText('注册趋势')).toBeTruthy();
    expect(screen.queryByText('机密指标')).toBeNull();
  });

  it('keeps readable neighbours when one card is forbidden at refresh time', async () => {
    const neighbour: CardView = { ...okCard, id: 2, position: 1, title: '留存对比', questionName: '留存查询' };
    vi.mocked(api.getDashboard).mockResolvedValue({ ...boardDetail, cards: [okCard, neighbour] });
    vi.mocked(api.refreshDashboard).mockResolvedValue({
      gameId: 1,
      version: 4,
      cards: [
        { cardId: 1, position: 0, status: 'FORBIDDEN', result: null, reason: null, latestVersion: null },
        { cardId: 2, position: 1, status: 'OK', result: resultFixture, reason: null, latestVersion: 2 },
      ],
    });
    render(<DashboardsPanel />);
    fireEvent.click(await screen.findByRole('button', { name: /运营看板/ }));
    fireEvent.click(await screen.findByRole('button', { name: '刷新看板卡片' }));
    expect(await screen.findByText('chart:1')).toBeTruthy();
    expect(screen.getByText('无权运行')).toBeTruthy();
    expect(screen.getByText('刷新时没有这张卡片引用的查询的读取权限。')).toBeTruthy();
    expect(screen.queryByText('注册趋势')).toBeNull();
    expect(screen.queryByText('活跃玩家')).toBeNull();
    expect(screen.getByText('留存对比')).toBeTruthy();
  });

  it('clears the board details when the refresh loses access to the whole board', async () => {
    const denied = Object.assign(new Error('没有访问此看板的权限'), { status: 403 });
    vi.mocked(api.getDashboard).mockResolvedValueOnce(boardDetail).mockRejectedValue(denied);
    vi.mocked(api.refreshDashboard).mockRejectedValueOnce(denied);
    render(<DashboardView id={5} gameId={1} onEdit={() => {}} onChanged={() => {}} />);
    expect(await screen.findByText('注册趋势')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '刷新看板卡片' }));
    expect(await screen.findByText('没有访问此看板的权限')).toBeTruthy();
    expect(screen.queryByRole('article', { name: '看板 运营看板' })).toBeNull();
    expect(screen.queryByText('注册趋势')).toBeNull();
  });

  it('discards refresh results that belong to another game', async () => {
    vi.mocked(api.refreshDashboard).mockResolvedValue({ gameId: 9, version: 4, cards: [okResult] });
    render(<DashboardView id={5} gameId={1} onEdit={() => {}} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: '刷新看板卡片' }));
    await waitFor(() => expect(api.refreshDashboard).toHaveBeenCalled());
    await act(async () => {});
    expect(screen.queryByText(/已按服务器并发上限刷新/)).toBeNull();
    expect(screen.queryByText('正常')).toBeNull();
    expect(screen.queryByText('chart:1')).toBeNull();
  });

  it('offers a one-click upgrade when the pinned question drifted', async () => {
    const updated = {
      ...boardDetail,
      version: 5,
      cards: [{ ...okCard, questionVersion: 3, latestVersion: 3 }],
    };
    vi.mocked(api.getDashboard)
      .mockResolvedValueOnce({ ...boardDetail, cards: [{ ...okCard, latestVersion: 3 }] })
      .mockResolvedValue(updated);
    vi.mocked(api.revalidateDashboardCard).mockResolvedValue(updated);
    vi.mocked(api.refreshDashboard).mockResolvedValue({ gameId: 1, version: 5, cards: [okResult] });
    render(<DashboardView id={5} gameId={1} onEdit={() => {}} onChanged={() => {}} />);
    expect(await screen.findByText('查询已更新到版本 3，这张卡片仍钉在版本 2，需重新校验后才会运行。')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '一键升级' }));
    await waitFor(() => expect(api.revalidateDashboardCard).toHaveBeenCalledWith(5, 1));
    await waitFor(() => expect(api.refreshDashboard).toHaveBeenCalled());
    await waitFor(() => expect(api.getDashboard).toHaveBeenCalledTimes(2));
    expect(await screen.findByText('chart:1')).toBeTruthy();
  });

  it('does not fetch abandoned card results after a pin upgrade completes off-screen', async () => {
    vi.mocked(api.getDashboard).mockResolvedValue({ ...boardDetail, cards: [{ ...okCard, latestVersion: 3 }] });
    let complete = () => {};
    vi.mocked(api.revalidateDashboardCard).mockImplementation(
      () =>
        new Promise((resolve) => {
          complete = () => resolve(boardDetail);
        }),
    );
    const changed = vi.fn();
    const { unmount } = render(<DashboardView id={5} gameId={1} onEdit={() => {}} onChanged={changed} />);
    fireEvent.click(await screen.findByRole('button', { name: '一键升级' }));
    expect(api.revalidateDashboardCard).toHaveBeenCalledWith(5, 1);
    unmount();
    await act(async () => complete());
    expect(api.refreshDashboard).not.toHaveBeenCalled();
    expect(changed).toHaveBeenCalledTimes(1);
  });

  it('keeps readable neighbours when one card times out during refresh', async () => {
    const neighbour: CardView = { ...okCard, id: 2, position: 1, title: '留存对比' };
    vi.mocked(api.getDashboard).mockResolvedValue({ ...boardDetail, cards: [okCard, neighbour] });
    vi.mocked(api.refreshDashboard).mockResolvedValue({
      gameId: 1,
      version: 4,
      cards: [
        {
          cardId: 1,
          position: 0,
          status: 'TIMEOUT',
          result: null,
          reason: '等待卡片超过 30 秒，已放弃等待；查询结果未知，不代表远端已取消',
          latestVersion: null,
        },
        { cardId: 2, position: 1, status: 'OK', result: resultFixture, reason: null, latestVersion: 2 },
      ],
    });
    render(<DashboardsPanel />);
    fireEvent.click(await screen.findByRole('button', { name: /运营看板/ }));
    fireEvent.click(await screen.findByRole('button', { name: '刷新看板卡片' }));
    expect(await screen.findByText('chart:1')).toBeTruthy();
    expect(screen.getByText('执行超时')).toBeTruthy();
    expect(screen.getByText(/结果未知，不代表远端已取消/)).toBeTruthy();
    expect(screen.getByText('留存对比')).toBeTruthy();
  });

  it('aborts an in-flight refresh when the board unmounts', async () => {
    let captured: AbortSignal | undefined;
    vi.mocked(api.refreshDashboard).mockImplementation((_id: number, signal?: AbortSignal) => {
      captured = signal;
      return new Promise(() => {});
    });
    const { unmount } = render(<DashboardView id={5} gameId={1} onEdit={() => {}} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: '刷新看板卡片' }));
    await waitFor(() => expect(captured?.aborted).toBe(false));
    unmount();
    expect(captured?.aborted).toBe(true);
  });

  it('shows blocked cards as removable placeholders and refuses to save until removed', async () => {
    vi.mocked(api.getDashboard).mockResolvedValue({ ...boardDetail, cards: [forbiddenCard] });
    render(<DashboardsPanel />);
    fireEvent.click(await screen.findByRole('button', { name: /运营看板/ }));
    fireEvent.click(await screen.findByRole('button', { name: '编辑看板' }));
    expect(await screen.findByText('无权访问的卡片')).toBeTruthy();
    expect(screen.getByText(/请先移除这些卡片再保存|读取权限/)).toBeTruthy();
    // The placeholder is not an editable object: no title input, no parameter inputs.
    expect(screen.queryByLabelText('卡片标题 1')).toBeNull();
    expect(screen.queryAllByLabelText(/覆盖 /)).toHaveLength(0);
    fireEvent.click(screen.getByRole('button', { name: '保存看板' }));
    expect(await screen.findByText('看板包含你无权读取或引用查询已删除的卡片，请先移除这些卡片再保存。')).toBeTruthy();
    expect(api.saveDashboard).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: '移除卡片 1' }));
    fireEvent.click(screen.getByRole('button', { name: '保存看板' }));
    expect(await screen.findByText('至少添加一张卡片。')).toBeTruthy();
    expect(api.saveDashboard).not.toHaveBeenCalled();
  });
});
