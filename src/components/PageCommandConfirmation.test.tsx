import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { MemoryRouter } from 'react-router-dom';
import * as commands from '../enterpriseApi';
import * as players from '../playerApi';
import { GamePlayerCommandReceiptRecovery } from './GamePlayerReceiptRecovery';
import { PageCommandConfirmation, type PageCommandRequest } from './PageCommandConfirmation';

const request: PageCommandRequest = {
  key: 'fixture.ban',
  version: 3,
  name: '封禁角色账号',
  requestKey: 'cb89149a-be63-4328-9458-3c487e8452b3',
  payload: { characterId: 'RoleA', reason: 'fixture' },
};
const scope = 'gmweb.player-command-receipts:[1,"operator",4,8]';

afterEach(() => {
  cleanup();
  sessionStorage.clear();
  vi.restoreAllMocks();
});

function openConfirmation() {
  vi.spyOn(commands, 'previewCommand').mockResolvedValue({
    data: {
      valid: true,
      targetKind: 'PLAYER',
      targetCount: 1,
      riskLevel: 'HIGH',
      approvalRequired: true,
      errors: [],
      warnings: [],
      destinationStamp: 'frozen',
    },
  });
  return render(
    <MemoryRouter>
      <PageCommandConfirmation request={request} onClose={() => {}} receiptScope={scope} />
      <GamePlayerCommandReceiptRecovery scope={scope} />
    </MemoryRouter>,
  );
}

it('checks a lost acceptance before allowing an exact replay of the original request', async () => {
  const submit = vi
    .spyOn(commands, 'submitCommand')
    .mockRejectedValueOnce(new TypeError('连接中断'))
    .mockResolvedValueOnce({ data: { id: 23, idText: '23', status: 'PENDING_APPROVAL' } });
  const lookup = vi.spyOn(players, 'findGamePlayerCommandReceipt').mockResolvedValueOnce(undefined);
  openConfirmation();
  fireEvent.click(await screen.findByRole('button', { name: '确认并申请审批' }));
  await screen.findByRole('alert');
  expect(sessionStorage.getItem(scope)).toBe(JSON.stringify([request.requestKey]));
  expect(screen.getByRole('button', { name: '核对受理结果' })).toBeTruthy();
  expect(screen.queryByRole('button', { name: '重试原申请' })).toBeNull();
  expect(screen.queryByRole('region', { name: '角色命令受理核对' })).toBeNull();
  expect(submit).toHaveBeenCalledTimes(1);
  fireEvent.click(screen.getByRole('button', { name: '核对受理结果' }));
  fireEvent.click(await screen.findByRole('button', { name: '重试原申请' }));
  await screen.findByText('任务 #23 · 等待审批');
  expect(lookup).toHaveBeenCalledWith(request.requestKey, expect.any(AbortSignal));
  expect(submit).toHaveBeenCalledTimes(2);
  for (const [key, payload, requestKey, version, , destination] of submit.mock.calls) {
    expect([key, payload, requestKey, version, destination]).toEqual([
      request.key,
      request.payload,
      request.requestKey,
      3,
      'frozen',
    ]);
  }
  expect(sessionStorage.getItem(scope)).toBeNull();
});

it('recovers an existing task without sending a second submission', async () => {
  const id = '9007199254740993';
  const submit = vi.spyOn(commands, 'submitCommand').mockRejectedValueOnce(new TypeError('连接中断'));
  vi.spyOn(players, 'findGamePlayerCommandReceipt').mockResolvedValueOnce({ taskId: id });
  const detail = vi
    .spyOn(commands, 'getCommandTaskStatus')
    .mockResolvedValueOnce({ id: Number(id), idText: id, status: 'PENDING_APPROVAL' });
  openConfirmation();
  fireEvent.click(await screen.findByRole('button', { name: '确认并申请审批' }));
  fireEvent.click(await screen.findByRole('button', { name: '核对受理结果' }));
  await screen.findByText(`任务 #${id} · 等待审批`);
  expect(detail).toHaveBeenCalledWith(id, expect.any(AbortSignal));
  expect(submit).toHaveBeenCalledTimes(1);
  expect(sessionStorage.getItem(scope)).toBeNull();
});

it('keeps an in-flight key on navigation and recovers it only in the original scope', async () => {
  const id = '9007199254740993';
  const submit = vi.spyOn(commands, 'submitCommand').mockImplementationOnce(() => new Promise(() => {}));
  const lookup = vi
    .spyOn(players, 'findGamePlayerCommandReceipt')
    .mockResolvedValueOnce(undefined)
    .mockResolvedValueOnce({ taskId: id });
  const confirmation = openConfirmation();
  fireEvent.click(await screen.findByRole('button', { name: '确认并申请审批' }));
  confirmation.unmount();
  expect(submit.mock.calls[0][4]?.aborted).toBe(true);
  expect(sessionStorage.getItem(scope)).toBe(JSON.stringify([request.requestKey]));
  const view = (value: string) => (
    <MemoryRouter>
      <GamePlayerCommandReceiptRecovery scope={value} />
    </MemoryRouter>
  );
  const restored = render(view('gmweb.player-command-receipts:[1,"operator",4,9]'));
  expect(screen.queryByRole('region', { name: '角色命令受理核对' })).toBeNull();
  restored.rerender(view(scope));
  fireEvent.click(screen.getByRole('button', { name: '核对受理结果' }));
  await screen.findByText('暂未查到受理记录。请稍后再次核对。');
  expect(sessionStorage.getItem(scope)).toBe(JSON.stringify([request.requestKey]));
  fireEvent.click(screen.getByRole('button', { name: '核对受理结果' }));
  const link = await screen.findByRole('link', { name: `查看已受理任务 #${id}` });
  expect(link.getAttribute('href')).toBe(`/commands?task=${id}`);
  fireEvent.click(link);
  expect(lookup).toHaveBeenCalledTimes(2);
  expect(submit).toHaveBeenCalledTimes(1);
  expect(sessionStorage.getItem(scope)).toBe(JSON.stringify([request.requestKey]));
});

it('clears a preview still open after a definitive rejection and keeps its normal retry', async () => {
  const rejected = Object.assign(new Error('配置冲突'), { status: 409 });
  vi.spyOn(commands, 'submitCommand').mockRejectedValueOnce(rejected);
  openConfirmation();
  fireEvent.click(await screen.findByRole('button', { name: '确认并申请审批' }));
  expect((await screen.findByRole('alert')).textContent).toBe('配置冲突');
  expect(sessionStorage.getItem(scope)).toBeNull();
  expect(screen.getByRole('button', { name: '重试提交' })).toBeTruthy();
  expect(screen.queryByRole('button', { name: '核对受理结果' })).toBeNull();
});

it('requires another acceptance check when a later lookup loses permission', async () => {
  const submit = vi.spyOn(commands, 'submitCommand').mockRejectedValueOnce(new TypeError('连接中断'));
  vi.spyOn(players, 'findGamePlayerCommandReceipt')
    .mockResolvedValueOnce(undefined)
    .mockRejectedValueOnce(new Error('权限已撤销'));
  openConfirmation();
  fireEvent.click(await screen.findByRole('button', { name: '确认并申请审批' }));
  fireEvent.click(await screen.findByRole('button', { name: '核对受理结果' }));
  await screen.findByRole('button', { name: '重试原申请' });
  fireEvent.click(screen.getByRole('button', { name: '核对受理结果' }));
  expect((await screen.findByRole('alert')).textContent).toBe('权限已撤销');
  expect(screen.queryByRole('button', { name: '重试原申请' })).toBeNull();
  expect(sessionStorage.getItem(scope)).toBe(JSON.stringify([request.requestKey]));
  expect(submit).toHaveBeenCalledTimes(1);
});
