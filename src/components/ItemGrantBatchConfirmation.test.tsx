import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { MemoryRouter } from 'react-router-dom';
import * as players from '../playerApi';
import { GamePlayerRewardPanel } from './GamePlayerRewardPanel';
import { ItemGrantBatchConfirmation } from './ItemGrantBatchConfirmation';
import { ItemGrantReceiptRecovery } from './GamePlayerReceiptRecovery';
import { itemGrantReceiptScope } from './gamePlayerReceiptStorage';

afterEach(() => {
  cleanup();
  sessionStorage.clear();
  vi.restoreAllMocks();
});

it('restores an unconfirmed batch after closing the confirmation on the same reward panel', async () => {
  const item = { id: '9007199254740993', name: '活动道具', itemRevision: 'item-v1', catalogueStamp: 'catalogue-v1' };
  vi.spyOn(players, 'searchGameRewardItems')
    .mockResolvedValueOnce([item])
    .mockResolvedValueOnce([{ ...item, itemRevision: 'item-v2', catalogueStamp: 'catalogue-v2' }]);
  const preview = vi.spyOn(players, 'previewItemGrantBatch').mockImplementation(async ({ characterIds }) => ({
    commandKey: 'grant',
    version: 7,
    targets: characterIds.map((characterId) => ({
      characterId,
      characterRevision: 'role-v1',
      lookupStamp: 'lookup-v1',
      environmentVersion: 3,
      destinationStamp: 'destination-v1',
    })),
  }));
  const submit = vi
    .spyOn(players, 'submitItemGrantBatch')
    .mockRejectedValueOnce(new TypeError('连接中断'))
    .mockResolvedValue({
      id: 45,
      gameId: 1,
      environmentId: 3,
      submitter: 'operator',
      createdAt: '2026-12-01T00:00:00Z',
      totals: { SUCCEEDED: 1, MANUAL_REVIEW: 1 },
      targets: [],
    });
  render(
    <MemoryRouter>
      <GamePlayerRewardPanel
        characterId="RoleA"
        observation={{
          commandKey: 'grant',
          commandVersion: 7,
          environmentVersion: 3,
          lookupStamp: 'lookup-v1',
          characterRevision: 'role-v1',
          maxQuantity: 10,
        }}
      />
    </MemoryRouter>,
  );
  fireEvent.click(screen.getByRole('button', { name: '搜索物品' }));
  fireEvent.change(await screen.findByLabelText('发放物品'), { target: { value: item.id } });
  fireEvent.change(screen.getByLabelText('发放原因'), { target: { value: '活动奖励' } });
  fireEvent.change(screen.getByLabelText('其他角色 ID（每行一个）'), { target: { value: 'RoleB' } });
  fireEvent.click(screen.getByRole('button', { name: '预览批次发放' }));
  fireEvent.click(await screen.findByRole('button', { name: '确认并申请批次审批' }));
  await screen.findByRole('alert');
  fireEvent.click(screen.getByRole('button', { name: '关闭' }));

  fireEvent.click(screen.getByRole('button', { name: '搜索物品' }));
  fireEvent.change(await screen.findByLabelText('发放物品'), { target: { value: item.id } });
  fireEvent.click(screen.getByRole('button', { name: '恢复批次发放确认' }));
  expect(screen.getByRole('alert').textContent).toContain('上次提交未取得受理回执');
  fireEvent.click(screen.getByRole('button', { name: '重试' }));
  await screen.findByRole('link', { name: '查看发奖批次' });
  expect(preview).toHaveBeenCalledTimes(1);
  expect(submit).toHaveBeenCalledTimes(2);
  expect(submit.mock.calls[1].slice(0, 2)).toEqual(submit.mock.calls[0].slice(0, 2));

  fireEvent.click(screen.getByRole('button', { name: '关闭' }));
  fireEvent.click(screen.getByRole('button', { name: '预览批次发放' }));
  fireEvent.click(await screen.findByRole('button', { name: '确认并申请批次审批' }));
  await screen.findByRole('link', { name: '查看发奖批次' });
  expect(preview).toHaveBeenCalledTimes(2);
  expect(submit.mock.calls[2][1]).not.toBe(submit.mock.calls[1][1]);
  expect(submit.mock.calls[2][0].draft.itemRevision).toBe('item-v2');
});

it('uses the same signed preview on retry and displays the states returned by the existing batch', async () => {
  const scope = itemGrantReceiptScope(1, 'operator', 1, 3);
  const key = 'cb89149a-be63-4328-9458-3c487e8452b3';
  const batchId = '9223372036854775807';
  const draft = {
    characterIds: ['RoleA', 'RoleB'],
    itemId: '9007199254740993',
    itemRevision: 'item-v1',
    catalogueStamp: 'catalogue-v1',
    quantity: 2,
    reason: '活动奖励',
  };
  const preview: players.ItemGrantBatchPreview = {
    commandKey: 'grant',
    version: 7,
    targets: draft.characterIds.map((characterId) => ({
      characterId,
      characterRevision: 'role-v1',
      lookupStamp: 'lookup-v1',
      environmentVersion: 3,
      destinationStamp: `destination-${characterId}`,
    })),
  };
  const load = vi.spyOn(players, 'previewItemGrantBatch').mockResolvedValue(preview);
  const submit = vi
    .spyOn(players, 'submitItemGrantBatch')
    .mockRejectedValueOnce(new TypeError('连接中断'))
    .mockResolvedValueOnce({
      id: Number(batchId),
      idText: batchId,
      gameId: 1,
      environmentId: 3,
      submitter: 'operator',
      createdAt: '2026-12-01T00:00:00Z',
      totals: { SUCCEEDED: 1, MANUAL_REVIEW: 1 },
      targets: [],
    });
  render(
    <MemoryRouter>
      <ItemGrantBatchConfirmation draft={draft} requestKey={key} receiptScope={scope} onClose={() => {}} />
    </MemoryRouter>,
  );
  fireEvent.click(await screen.findByRole('button', { name: '确认并申请批次审批' }));
  const failure = await screen.findByRole('alert');
  expect(failure.textContent).toContain('连接中断');
  expect(failure.textContent).toContain('重试将沿用原申请');
  expect(sessionStorage.getItem(scope)).toBe(JSON.stringify([key]));
  expect(screen.getByRole('button', { name: '关闭' })).toBeTruthy();
  expect(screen.queryByRole('link', { name: '查看发奖批次' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '重试' }));
  const receipt = await screen.findByRole('link', { name: '查看发奖批次' });
  expect(receipt.getAttribute('href')).toBe(`/commands?itemGrantBatch=${batchId}`);
  expect(screen.getByRole('status').textContent).toContain('已完成 1');
  expect(screen.getByRole('status').textContent).toContain('等待人工复核 1');
  expect(screen.getByRole('status').textContent).not.toContain('等待审批');
  expect(sessionStorage.getItem(scope)).toBeNull();
  expect(load).toHaveBeenCalledTimes(1);
  expect(submit).toHaveBeenCalledTimes(2);
  for (const [input, sentKey] of submit.mock.calls) {
    expect(input).toEqual({ draft, preview });
    expect(sentKey).toBe(key);
  }
});

it('keeps only the request key after leaving during submission, and checks it without resubmitting', async () => {
  const scope = itemGrantReceiptScope(1, 'operator', 1, 3);
  const anotherScope = itemGrantReceiptScope(1, 'operator', 1, 4);
  const key = 'cb89149a-be63-4328-9458-3c487e8452b3';
  const draft = {
    characterIds: ['RoleA', 'RoleB'],
    itemId: '42',
    itemRevision: 'item-v1',
    catalogueStamp: 'catalogue-v1',
    quantity: 2,
    reason: '审批理由',
  };
  vi.spyOn(players, 'previewItemGrantBatch').mockResolvedValue({ commandKey: 'grant', version: 7, targets: [] });
  const submit = vi.spyOn(players, 'submitItemGrantBatch').mockImplementation(() => new Promise(() => {}));
  const find = vi
    .spyOn(players, 'findItemGrantReceipt')
    .mockResolvedValueOnce(undefined)
    .mockResolvedValueOnce({ batchId: '9007199254740993' });
  const view = render(
    <MemoryRouter>
      <ItemGrantBatchConfirmation draft={draft} requestKey={key} receiptScope={scope} onClose={() => {}} />
    </MemoryRouter>,
  );
  fireEvent.click(await screen.findByRole('button', { name: '确认并申请批次审批' }));
  expect(sessionStorage.getItem(scope)).toBe(JSON.stringify([key]));
  view.unmount();
  expect(submit.mock.calls[0][2]?.aborted).toBe(true);

  render(
    <MemoryRouter>
      <ItemGrantReceiptRecovery scope={anotherScope} />
      <ItemGrantReceiptRecovery scope={scope} />
    </MemoryRouter>,
  );
  const check = screen.getByRole('button', { name: '核对受理结果' });
  fireEvent.click(check);
  expect((await screen.findByRole('status')).textContent).toContain('暂未查到受理记录');
  expect(sessionStorage.getItem(scope)).toBe(JSON.stringify([key]));
  fireEvent.click(check);
  const receipt = await screen.findByRole('link', { name: '查看已受理批次 #9007199254740993' });
  expect(receipt.getAttribute('href')).toBe('/commands?itemGrantBatch=9007199254740993');
  expect(find).toHaveBeenCalledTimes(2);
  expect(find).toHaveBeenLastCalledWith(key, expect.any(AbortSignal));
  expect(submit).toHaveBeenCalledTimes(1);
  fireEvent.click(receipt);
  expect(sessionStorage.getItem(scope)).toBe(JSON.stringify([key]));
});
