import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useNavigate } from 'react-router-dom';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import * as commands from '../../enterpriseApi';
import * as attachments from '../../pageAttachments';
import * as players from '../../playerApi';
import { GamePlayerCommandReceiptRecovery, ItemGrantReceiptRecovery } from '../GamePlayerReceiptRecovery';
import { itemGrantReceiptScope, playerCommandReceiptScope } from '../gamePlayerReceiptStorage';
import { CommandCenterPage } from './CommandCenterPage';

const scope = vi.hoisted(() => ({ gameId: 4, environmentId: 8, username: 'operator' }));
vi.mock('../../scope', () => ({ useScope: () => ({ gameId: scope.gameId, environmentId: scope.environmentId }) }));
vi.mock('../../auth', async (original) => ({
  ...(await original<typeof import('../../auth')>()),
  useAuth: () => ({ user: { tenantId: 1, username: scope.username, role: 'ADMIN' } }),
}));

const key = 'cb89149a-be63-4328-9458-3c487e8452b3';
const id = '9007199254740993';
const commandScope = playerCommandReceiptScope(1, 'operator', 4, 8);
const batchScope = itemGrantReceiptScope(1, 'operator', 4, 8);
const stored = JSON.stringify([key]);
const task = { id: Number(id), idText: id, status: 'PENDING_APPROVAL', operatorName: 'operator' };
const batch: players.ItemGrantBatch = {
  id: Number(id),
  idText: id,
  gameId: 4,
  environmentId: 8,
  submitter: 'operator',
  createdAt: '2026-12-02T00:00:00Z',
  totals: { PENDING_APPROVAL: 1 },
  targets: [],
};

function Back() {
  const navigate = useNavigate();
  return <button onClick={() => navigate(-1)}>返回原页</button>;
}

function workspace() {
  return (
    <MemoryRouter initialEntries={['/players']}>
      <Back />
      <Routes>
        <Route
          path="/players"
          element={
            <>
              <GamePlayerCommandReceiptRecovery scope={commandScope} />
              <ItemGrantReceiptRecovery scope={batchScope} />
            </>
          }
        />
        <Route path="/commands" element={<CommandCenterPage />} />
      </Routes>
    </MemoryRouter>
  );
}

beforeEach(() => {
  Object.assign(scope, { gameId: 4, environmentId: 8, username: 'operator' });
  vi.spyOn(commands, 'listCommandDefinitions').mockResolvedValue([]);
  vi.spyOn(commands, 'listCommandTasks').mockResolvedValue([]);
});

afterEach(() => {
  cleanup();
  sessionStorage.clear();
  vi.restoreAllMocks();
});

it('keeps a recovered command available when its detail request is interrupted', async () => {
  sessionStorage.setItem(commandScope, stored);
  const submit = vi.spyOn(commands, 'submitCommand');
  const lookup = vi.spyOn(players, 'findGamePlayerCommandReceipt').mockResolvedValue({ taskId: id });
  const detail = vi
    .spyOn(commands, 'getCommandTaskStatus')
    .mockRejectedValueOnce(new TypeError('任务详情连接中断'))
    .mockResolvedValueOnce(task);
  render(workspace());

  fireEvent.click(screen.getByRole('button', { name: '核对受理结果' }));
  fireEvent.click(await screen.findByRole('link', { name: '查看已受理任务 #' + id }));
  await screen.findByText('任务详情连接中断');
  expect(sessionStorage.getItem(commandScope)).toBe(stored);
  fireEvent.click(screen.getByRole('button', { name: '返回原页' }));
  fireEvent.click(screen.getByRole('button', { name: '核对受理结果' }));
  fireEvent.click(await screen.findByRole('link', { name: '查看已受理任务 #' + id }));
  await screen.findByRole('heading', { name: '命令任务 #' + id });
  expect(sessionStorage.getItem(commandScope)).toBeNull();
  expect(detail.mock.calls.map(([taskId]) => taskId)).toEqual([id, id]);
  expect(lookup.mock.calls.map(([requestKey]) => requestKey)).toEqual([key, key]);
  expect(submit).not.toHaveBeenCalled();
});

it('only clears a recovered batch after permission permits reading the matching batch', async () => {
  sessionStorage.setItem(batchScope, stored);
  const submit = vi.spyOn(players, 'submitItemGrantBatch');
  vi.spyOn(players, 'findItemGrantReceipt').mockResolvedValue({ batchId: id });
  const read = vi
    .spyOn(players, 'getItemGrantBatch')
    .mockRejectedValueOnce(Object.assign(new Error('批次详情权限不足'), { status: 403 }))
    .mockResolvedValueOnce({ ...batch, idText: '9007199254740992' })
    .mockResolvedValueOnce(batch);
  render(workspace());

  fireEvent.click(screen.getByRole('button', { name: '核对受理结果' }));
  fireEvent.click(await screen.findByRole('link', { name: '查看已受理批次 #' + id }));
  await screen.findByText('批次详情权限不足');
  expect(sessionStorage.getItem(batchScope)).toBe(stored);
  fireEvent.click(screen.getByRole('button', { name: '刷新批次' }));
  await screen.findByText('受理回执与批次详情不匹配');
  expect(screen.queryByRole('table', { name: '发奖批次明细' })).toBeNull();
  expect(sessionStorage.getItem(batchScope)).toBe(stored);
  fireEvent.click(screen.getByRole('button', { name: '刷新批次' }));
  await screen.findByRole('table', { name: '发奖批次明细' });
  expect(sessionStorage.getItem(batchScope)).toBeNull();
  expect(read.mock.calls.map(([batchId]) => batchId)).toEqual([id, id, id]);
  expect(submit).not.toHaveBeenCalled();
});

it('keeps the request key when the original detail request ends after changing environments', async () => {
  sessionStorage.setItem(commandScope, stored);
  vi.spyOn(players, 'findGamePlayerCommandReceipt').mockResolvedValue({ taskId: id });
  let resolveOriginal: (value: typeof task) => void = () => {};
  const first = new Promise<typeof task>((resolve) => {
    resolveOriginal = resolve;
  });
  const detail = vi
    .spyOn(commands, 'getCommandTaskStatus')
    .mockReturnValueOnce(first)
    .mockRejectedValue(new Error('任务不在当前环境'));
  const view = render(workspace());

  fireEvent.click(screen.getByRole('button', { name: '核对受理结果' }));
  fireEvent.click(await screen.findByRole('link', { name: '查看已受理任务 #' + id }));
  await waitFor(() => expect(detail).toHaveBeenCalledTimes(1));
  scope.environmentId = 9;
  view.rerender(workspace());
  await screen.findByText('任务不在当前环境');
  expect(detail.mock.calls[0][1]?.aborted).toBe(true);
  await act(async () => resolveOriginal(task));
  expect(screen.queryByRole('heading', { name: '命令任务 #' + id })).toBeNull();
  expect(sessionStorage.getItem(commandScope)).toBe(stored);
});

it('does not clear a receipt from another account when the current account can also read the task', async () => {
  const otherScope = playerCommandReceiptScope(1, 'another-admin', 4, 8);
  sessionStorage.setItem(commandScope, stored);
  sessionStorage.setItem(otherScope, stored);
  scope.username = 'another-admin';
  vi.spyOn(commands, 'getCommandTaskStatus').mockResolvedValue(task);
  render(
    <MemoryRouter
      initialEntries={[
        {
          pathname: '/commands',
          search: '?task=' + id,
          state: { gamePlayerReceipt: { scope: commandScope, requestKey: key, id } },
        },
      ]}
    >
      <CommandCenterPage />
    </MemoryRouter>,
  );

  await screen.findByRole('heading', { name: '命令任务 #' + id });
  expect(sessionStorage.getItem(commandScope)).toBe(stored);
  expect(sessionStorage.getItem(otherScope)).toBe(stored);
});

it('finds an exact operation with the current status and keeps the search when opening its original task', async () => {
  const operationId = 'cmd-original+A1';
  const original = { ...task, operationId, status: 'MANUAL_REVIEW' };
  const old = { ...task, idText: '17', operationId: 'cmd-earlier', status: 'MANUAL_REVIEW' };
  let finishOld: (tasks: commands.CommandTaskStatus[]) => void = () => {};
  const pending = new Promise<commands.CommandTaskStatus[]>((resolve) => {
    finishOld = resolve;
  });
  const tasks = vi.mocked(commands.listCommandTasks).mockImplementation(async ({ status, operationId: operation }) => {
    if (status !== 'MANUAL_REVIEW') return [];
    if (operation === old.operationId) return pending;
    return operation === operationId ? [original] : [];
  });
  const detail = vi.spyOn(commands, 'getCommandTaskStatus').mockResolvedValue(original);
  vi.spyOn(attachments, 'listCommandAttachments').mockResolvedValue([]);
  render(
    <MemoryRouter initialEntries={['/commands']}>
      <CommandCenterPage />
    </MemoryRouter>,
  );

  fireEvent.change(screen.getByRole('combobox', { name: '状态' }), { target: { value: 'MANUAL_REVIEW' } });
  function find(value: string) {
    fireEvent.change(screen.getByRole('searchbox', { name: '操作 ID' }), { target: { value } });
    fireEvent.click(screen.getByRole('button', { name: '查找操作' }));
  }
  find(old.operationId);
  await waitFor(() =>
    expect(tasks).toHaveBeenLastCalledWith(
      { operationId: old.operationId, status: 'MANUAL_REVIEW' },
      expect.anything(),
    ),
  );
  const oldSignal = tasks.mock.lastCall?.[1];
  find(' ' + operationId + ' ');
  const link = await screen.findByRole('link', { name: '#' + id });
  expect(new URL(link.getAttribute('href') ?? '', 'https://example.invalid').searchParams.get('operationId')).toBe(
    operationId,
  );
  expect(oldSignal?.aborted).toBe(true);
  await act(async () => finishOld([old]));
  expect(screen.queryByRole('link', { name: '#17' })).toBeNull();

  fireEvent.click(link);
  await screen.findByRole('heading', { name: '命令任务 #' + id });
  expect(detail).toHaveBeenCalledWith(id, expect.anything());
  fireEvent.click(screen.getByRole('button', { name: '关闭详情' }));
  expect(screen.getByRole('link', { name: '#' + id })).toBeTruthy();
  expect((screen.getByRole('searchbox', { name: '操作 ID' }) as HTMLInputElement).value).toBe(operationId);
  fireEvent.click(screen.getByRole('button', { name: '清除操作 ID' }));
  await waitFor(() =>
    expect(tasks).toHaveBeenLastCalledWith({ operationId: '', status: 'MANUAL_REVIEW' }, expect.anything()),
  );
  await screen.findByText('暂无命令任务');
});

it('reconciles an unknown result in place and refreshes the batch only after a verified task response', async () => {
  const unknown: players.ItemGrantTargetResult = {
    taskId: Number(id),
    taskIdText: id,
    characterId: '00042',
    itemId: '000001',
    quantity: 6,
    reason: '补偿',
    requestedBy: 'original-operator',
    status: 'MANUAL_REVIEW',
    operationId: 'cmd-original-00042',
    canRetry: false,
    canReconcileReceipt: true,
  };
  const unbound = {
    ...unknown,
    taskId: 31,
    taskIdText: '31',
    characterId: '00043',
    operationId: 'cmd-original-00043',
    canReconcileReceipt: false,
  };
  const read = vi
    .spyOn(players, 'getItemGrantBatch')
    .mockResolvedValueOnce({ ...batch, totals: { MANUAL_REVIEW: 2 }, targets: [unknown, unbound] })
    .mockResolvedValueOnce({
      ...batch,
      totals: { SUCCEEDED: 1, MANUAL_REVIEW: 1 },
      targets: [{ ...unknown, status: 'SUCCEEDED', canReconcileReceipt: false }, unbound],
    });
  let settle: (value: commands.CommandTaskStatus) => void = () => {};
  const waiting = new Promise<commands.CommandTaskStatus>((resolve) => {
    settle = resolve;
  });
  const check = vi
    .spyOn(commands, 'decideCommand')
    .mockRejectedValueOnce(Object.assign(new Error('游戏未返回匹配的回执'), { status: 409 }))
    .mockReturnValueOnce(waiting);
  const submit = vi.spyOn(players, 'submitItemGrantRetry');
  render(
    <MemoryRouter initialEntries={['/commands?itemGrantBatch=' + id]}>
      <CommandCenterPage />
    </MemoryRouter>,
  );
  const name = '核对 00042 的发奖回执';
  fireEvent.click(await screen.findByRole('button', { name }));
  await screen.findByText('游戏未返回匹配的回执');
  expect(read).toHaveBeenCalledTimes(1);
  expect(screen.queryByRole('button', { name: '核对 00043 的发奖回执' })).toBeNull();
  const original = screen.getByRole('link', { name: '操作 ID ' + unknown.operationId });
  expect(original.getAttribute('href')).toBe('/commands?operationId=' + unknown.operationId);

  const button = screen.getByRole('button', { name }) as HTMLButtonElement;
  fireEvent.click(button);
  expect(button.disabled).toBe(true);
  fireEvent.click(button);
  expect(check).toHaveBeenCalledTimes(2);
  expect(check).toHaveBeenLastCalledWith(id, 'reconcile-item-grant', undefined, expect.any(AbortSignal));
  await act(async () => settle({ ...task, status: 'SUCCEEDED' }));
  await screen.findByText('已完成 1 · 等待人工复核 1');
  expect(screen.queryByRole('button', { name })).toBeNull();
  expect(read).toHaveBeenCalledTimes(2);
  expect(submit).not.toHaveBeenCalled();
});
