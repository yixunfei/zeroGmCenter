import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { MemoryRouter } from 'react-router-dom';
import * as players from '../playerApi';
import { GamePlayerAssetPanel } from './GamePlayerAssetPanel';
import { GamePlayerPanel } from './GamePlayerPanel';

vi.mock('../playerApi', async (importOriginal) => ({
  ...(await importOriginal<typeof players>()),
  gamePlayerCapabilities: vi.fn(),
  gamePlayerOperationHistory: vi.fn(),
  readGameCharacter: vi.fn(),
  readGameCharacterAssets: vi.fn(),
  previewGameCharacterBalance: vi.fn(),
}));

const time = '2026-11-30T01:00:00Z';
const taskId = '9007199254740993';

beforeEach(() => {
  vi.mocked(players.gamePlayerCapabilities).mockResolvedValue({ lookup: false, assets: false, history: true });
});

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

it('opens saved command tasks and uses the server cursor when the role profile protocol is unavailable', async () => {
  vi.mocked(players.gamePlayerOperationHistory)
    .mockResolvedValueOnce({
      items: [
        { taskId, kind: 'PLAYER_STATUS', status: 'PENDING_APPROVAL', failedItems: 0, createdAt: time, updatedAt: time },
      ],
      nextBeforeId: taskId,
    })
    .mockResolvedValueOnce({
      items: [
        {
          taskId: '22',
          kind: 'PLAYER_ITEM_GRANT',
          status: 'MANUAL_REVIEW',
          failedItems: 1,
          failureClass: 'UNKNOWN',
          createdAt: time,
          updatedAt: time,
        },
      ],
    });
  render(
    <MemoryRouter>
      <GamePlayerPanel />
    </MemoryRouter>,
  );
  fireEvent.change(await screen.findByRole('searchbox', { name: '角色 ID' }), { target: { value: 'RoleA' } });
  fireEvent.click(screen.getByRole('button', { name: '查询操作记录' }));
  const pending = await screen.findByRole('link', { name: `查看待审任务 #${taskId}` });
  expect(pending.getAttribute('href')).toBe(`/commands?task=${taskId}`);
  expect(players.readGameCharacter).not.toHaveBeenCalled();
  const history = screen.getByRole('region', { name: '角色操作记录' });
  fireEvent.click(within(history).getByRole('button', { name: '下一页操作记录' }));
  expect(await within(history).findByText(/远端结果待核对/)).toBeTruthy();
  expect(players.gamePlayerOperationHistory).toHaveBeenLastCalledWith(
    'RoleA',
    { beforeId: taskId, kind: '', status: '' },
    expect.any(AbortSignal),
  );
});

it('combines operation and status filters and ignores an old page returned after the change', async () => {
  const pending = {
    taskId,
    kind: 'PLAYER_STATUS',
    status: 'PENDING_APPROVAL',
    failedItems: 0,
    createdAt: time,
    updatedAt: time,
  };
  const older = { ...pending, taskId: '21' };
  const review = {
    ...pending,
    taskId: '22',
    kind: 'PLAYER_ITEM_GRANT',
    status: 'MANUAL_REVIEW',
    failureClass: 'UNKNOWN',
  };
  let finishOld: (value: players.GamePlayerOperationHistory) => void = () => {};
  const oldPage = new Promise<players.GamePlayerOperationHistory>((resolve) => {
    finishOld = resolve;
  });
  vi.mocked(players.gamePlayerOperationHistory).mockImplementation((_character, filters) => {
    if (filters.beforeId) return oldPage;
    if (filters.kind === 'PLAYER_ITEM_GRANT' && filters.status === 'MANUAL_REVIEW')
      return Promise.resolve({ items: [review] });
    if (filters.kind) return Promise.resolve({ items: [] });
    return Promise.resolve({ items: [pending], nextBeforeId: taskId });
  });

  render(
    <MemoryRouter>
      <GamePlayerPanel />
    </MemoryRouter>,
  );
  fireEvent.change(await screen.findByRole('searchbox', { name: '角色 ID' }), { target: { value: 'RoleA' } });
  fireEvent.click(screen.getByRole('button', { name: '查询操作记录' }));
  const history = screen.getByRole('region', { name: '角色操作记录' });
  await within(history).findByRole('link', { name: `查看待审任务 #${taskId}` });
  fireEvent.click(within(history).getByRole('button', { name: '下一页操作记录' }));
  const previous = vi.mocked(players.gamePlayerOperationHistory).mock.lastCall?.[2];
  expect(previous?.aborted).toBe(false);
  fireEvent.change(within(history).getByRole('combobox', { name: '操作类型' }), {
    target: { value: 'PLAYER_ITEM_GRANT' },
  });
  expect(previous?.aborted).toBe(true);
  fireEvent.change(within(history).getByRole('combobox', { name: '任务状态' }), { target: { value: 'MANUAL_REVIEW' } });
  expect(await within(history).findByRole('link', { name: '查看任务 #22' })).toBeTruthy();
  expect(players.gamePlayerOperationHistory).toHaveBeenLastCalledWith(
    'RoleA',
    { beforeId: undefined, kind: 'PLAYER_ITEM_GRANT', status: 'MANUAL_REVIEW' },
    expect.any(AbortSignal),
  );
  await act(async () => finishOld({ items: [older] }));
  expect(within(history).queryByRole('link', { name: '查看待审任务 #21' })).toBeNull();
  expect((within(history).getByRole('button', { name: '上一页操作记录' }) as HTMLButtonElement).disabled).toBe(true);
});

it('clears the visible history when a refresh loses the current permission', async () => {
  vi.mocked(players.gamePlayerOperationHistory)
    .mockResolvedValueOnce({
      items: [{ taskId, kind: 'PLAYER_CHAT', status: 'SUCCEEDED', failedItems: 0, createdAt: time, updatedAt: time }],
    })
    .mockRejectedValueOnce(new Error('权限不足'));
  render(
    <MemoryRouter>
      <GamePlayerPanel />
    </MemoryRouter>,
  );
  fireEvent.change(await screen.findByRole('searchbox', { name: '角色 ID' }), { target: { value: 'RoleA' } });
  fireEvent.click(screen.getByRole('button', { name: '查询操作记录' }));
  await screen.findByRole('link', { name: `查看任务 #${taskId}` });
  fireEvent.click(screen.getByRole('button', { name: '刷新操作记录' }));
  expect((await screen.findByRole('alert')).textContent).toContain('权限不足');
  expect(screen.queryByRole('link', { name: `查看任务 #${taskId}` })).toBeNull();
});

it('keeps the source and receipt time attached to the latest role and its separately loaded assets', async () => {
  vi.mocked(players.gamePlayerCapabilities).mockResolvedValue({ lookup: true, assets: true, history: false });
  let finishOld: (value: players.GameCharacter) => void = () => {};
  const old = new Promise<players.GameCharacter>((resolve) => {
    finishOld = resolve;
  });
  const receipt = { source: 'GAME_PROFILE' as const, gameId: '1', environmentId: '5', receivedAt: time };
  const assetTime = '2026-11-30T01:01:00Z';
  vi.mocked(players.readGameCharacter)
    .mockReturnValueOnce(old)
    .mockResolvedValueOnce({ characterId: 'RoleB', found: true, name: '新角色', receipt })
    .mockResolvedValueOnce({ characterId: 'missing', found: false, receipt });
  vi.mocked(players.readGameCharacterAssets)
    .mockResolvedValueOnce({
      characterId: 'RoleB',
      found: true,
      items: [],
      balances: [],
      itemsTruncated: false,
      receipt: { ...receipt, source: 'GAME_ASSETS', receivedAt: assetTime },
    })
    .mockRejectedValueOnce(new Error('资产读取失败'));
  render(
    <MemoryRouter>
      <GamePlayerPanel scopeLabel="验收游戏 · 测试环境" />
    </MemoryRouter>,
  );
  const input = await screen.findByRole('searchbox', { name: '角色 ID' });
  const submit = screen.getByRole('button', { name: '查询角色' });
  expect(screen.getByText('验收游戏 · 测试环境')).toBeTruthy();
  fireEvent.change(input, { target: { value: 'RoleA' } });
  fireEvent.click(submit);
  fireEvent.change(input, { target: { value: 'RoleB' } });
  fireEvent.click(submit);
  expect(vi.mocked(players.readGameCharacter).mock.calls[0][1]?.aborted).toBe(true);
  const profile = screen.getByRole('region', { name: '游戏角色查询' });
  await within(profile).findByRole('heading', { name: '新角色' });
  expect(within(profile).getByText(/来源 游戏角色接口/)).toBeTruthy();
  expect(profile.querySelector('time')?.getAttribute('datetime')).toBe(time);

  await act(async () =>
    finishOld({
      characterId: 'RoleA',
      found: true,
      name: '旧角色',
      receipt: { ...receipt, receivedAt: '2020-01-01T00:00:00Z' },
    }),
  );
  expect(within(profile).queryByRole('heading', { name: '旧角色' })).toBeNull();
  expect(profile.querySelector('time')?.getAttribute('datetime')).toBe(time);

  const assets = screen.getByRole('region', { name: '角色资产' });
  fireEvent.click(within(assets).getByRole('button', { name: '读取资产' }));
  await within(assets).findByText(/来源 游戏资产接口/);
  expect(assets.querySelector('time')?.getAttribute('datetime')).toBe(assetTime);
  expect(profile.querySelector('time')?.getAttribute('datetime')).toBe(time);
  fireEvent.click(within(assets).getByRole('button', { name: '刷新资产' }));
  await within(assets).findByRole('alert');
  expect(assets.querySelector('time')).toBeNull();

  fireEvent.change(input, { target: { value: 'missing' } });
  fireEvent.click(submit);
  await within(profile).findByText('未找到该角色');
  expect(profile.querySelector('time')?.getAttribute('datetime')).toBe(time);
  expect(screen.queryByRole('region', { name: '角色资产' })).toBeNull();
});

it('uses the freshly returned decimal facts and clears the preview after editing or hiding balances', async () => {
  const characterId = '0009007199254740993';
  const receipt = { source: 'GAME_ASSETS' as const, gameId: '1', environmentId: '5', receivedAt: time };
  const asset = {
    characterId,
    found: true,
    balances: [{ currency: 'GOLD', amount: '9007199254740993.000123' }],
    items: [],
    itemsTruncated: false,
    receipt,
    canPreviewBalance: true,
  };
  vi.mocked(players.readGameCharacterAssets)
    .mockResolvedValueOnce(asset)
    .mockResolvedValueOnce({
      ...asset,
      balances: [{ currency: 'GOLD', amount: '[REDACTED]' }],
      canPreviewBalance: false,
    });
  let resolveOld: (value: players.BalancePreview) => void = () => {};
  const old = new Promise<players.BalancePreview>((resolve) => {
    resolveOld = resolve;
  });
  const latest: players.BalancePreview = {
    characterId,
    currency: 'GOLD',
    direction: 'ADD',
    amount: '0.000000000001',
    before: '9007199254740994.000123',
    after: '9007199254740994.000123000001',
    withinAssetRange: true,
    receipt: { ...receipt, receivedAt: '2026-11-30T01:09:00Z' },
  };
  const preview = vi.mocked(players.previewGameCharacterBalance).mockReturnValueOnce(old).mockResolvedValueOnce(latest);
  render(<GamePlayerAssetPanel characterId={characterId} />);
  fireEvent.click(screen.getByRole('button', { name: '读取资产' }));
  const region = await screen.findByRole('region', { name: '余额调整预览' });
  const amount = within(region).getByRole('textbox', { name: '调整金额' });
  const submit = within(region).getByRole('button', { name: '计算预估余额' });
  fireEvent.change(amount, { target: { value: '1' } });
  fireEvent.click(submit);
  fireEvent.change(amount, { target: { value: latest.amount } });
  expect(preview.mock.calls[0][1]?.aborted).toBe(true);
  fireEvent.click(submit);
  await within(region).findByText(latest.after, { exact: true });
  expect(preview.mock.calls[1][0]).toEqual({ characterId, currency: 'GOLD', direction: 'ADD', amount: latest.amount });
  expect(region.querySelector('time')?.dateTime).toBe(latest.receipt.receivedAt);
  await act(async () => resolveOld({ ...latest, amount: '1', after: '9007199254740994.000000' }));
  expect(within(region).queryByText('9007199254740994.000000', { exact: true })).toBeNull();

  fireEvent.click(screen.getByRole('button', { name: '刷新资产' }));
  await screen.findByText('[REDACTED]', { exact: true });
  expect(screen.queryByRole('region', { name: '余额调整预览' })).toBeNull();
});
