import '@testing-library/jest-dom/vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { useState } from 'react';
import { MemoryRouter } from 'react-router-dom';
import { SupportTicketWorkflows } from './SupportTicketWorkflows';
import { readReviewOptions, readTicketWorkflows, startTicketReview, type TicketSummary } from './supportApi';

let writable = true;
const { clearScope } = vi.hoisted(() => ({ clearScope: vi.fn() }));
vi.mock('../scope', () => ({ useScope: () => ({ setGameId: clearScope }) }));
vi.mock('../auth', () => ({ useAuth: () => ({ user: { username: 'operator' } }), hasPermission: () => writable }));
vi.mock('./supportApi', async (original) => ({
  ...(await original<typeof import('./supportApi')>()),
  readReviewOptions: vi.fn(),
  readTicketWorkflows: vi.fn(),
  startTicketReview: vi.fn(),
}));
const id = '9007199254740993';
const ticket: TicketSummary = {
  id,
  title: '账号反馈',
  status: 'OPEN',
  version: '0',
  createdBy: 'owner',
  createdAt: '',
  updatedAt: '',
};
const link = {
  id: '11',
  requestedBy: 'operator',
  reason: '请独立核对',
  createdAt: '2026-11-27T00:00:00Z',
  available: true,
  workflow: { id: '9007199254740995', key: 'review', version: 2, status: 'PENDING' },
};
beforeEach(() => {
  writable = true;
  vi.resetAllMocks();
  vi.mocked(readReviewOptions).mockResolvedValue([{ key: 'review', version: 2 }]);
  vi.mocked(readTicketWorkflows).mockResolvedValue({ items: [], nextAfter: null });
  vi.mocked(startTicketReview).mockResolvedValue({ ticket: { ...ticket, version: '1' }, link });
});
afterEach(cleanup);

async function fill() {
  fireEvent.click(screen.getByRole('button', { name: '发起人工流程' }));
  await screen.findByRole('option', { name: 'review v2' });
  fireEvent.change(screen.getByRole('combobox', { name: '人工流程版本' }), {
    target: { value: 'review:2' },
  });
  fireEvent.change(screen.getByLabelText('流程申请原因'), { target: { value: '请独立核对' } });
}

it('keeps exact IDs, blocks double submission and replays an unknown response with the original key', async () => {
  let reject!: (error: Error) => void;
  vi.mocked(startTicketReview)
    .mockReturnValueOnce(
      new Promise((_resolve, fail) => {
        reject = fail;
      }),
    )
    .mockResolvedValueOnce({ ticket: { ...ticket, version: '1' }, link });
  render(
    <MemoryRouter>
      <SupportTicketWorkflows id={id} ticket={ticket} refresh={vi.fn()} />
    </MemoryRouter>,
  );
  await fill();
  fireEvent.click(screen.getByRole('button', { name: '确认发起人工流程' }));
  fireEvent.click(screen.getByRole('button', { name: '正在申请…' }));
  expect(startTicketReview).toHaveBeenCalledTimes(1);
  reject(new Error('响应不明'));
  await screen.findByText('响应不明');
  fireEvent.click(screen.getByRole('button', { name: '确认发起人工流程' }));
  await waitFor(() => expect(startTicketReview).toHaveBeenCalledTimes(2));
  expect(vi.mocked(startTicketReview).mock.calls[0][0]).toBe(id);
  expect(vi.mocked(startTicketReview).mock.calls[0][1]).toEqual({
    expectedVersion: '0',
    definitionKey: 'review',
    definitionVersion: '2',
    reason: '请独立核对',
  });
  expect(vi.mocked(startTicketReview).mock.calls[1]).toEqual(vi.mocked(startTicketReview).mock.calls[0]);
});

it('retains the draft across a parent refresh after 409 and submits the new version with a new key', async () => {
  vi.mocked(startTicketReview)
    .mockRejectedValueOnce(Object.assign(new Error('工单已更新'), { status: 409 }))
    .mockResolvedValueOnce({ ticket: { ...ticket, version: '3' }, link });
  function Parent() {
    const [current, setCurrent] = useState<TicketSummary | undefined>(ticket);
    return (
      <SupportTicketWorkflows
        id={id}
        ticket={current}
        refresh={() => {
          setCurrent(undefined);
          queueMicrotask(() => setCurrent({ ...ticket, version: '2' }));
        }}
      />
    );
  }
  render(
    <MemoryRouter>
      <Parent />
    </MemoryRouter>,
  );
  await fill();
  fireEvent.click(screen.getByRole('button', { name: '确认发起人工流程' }));
  await screen.findByText('工单已更新');
  expect(screen.getByLabelText('流程申请原因')).toHaveValue('请独立核对');
  await waitFor(() => expect(screen.getByRole('button', { name: '确认发起人工流程' })).toBeEnabled());
  fireEvent.click(screen.getByRole('button', { name: '确认发起人工流程' }));
  await waitFor(() => expect(startTicketReview).toHaveBeenCalledTimes(2));
  const [first, second] = vi.mocked(startTicketReview).mock.calls;
  expect(second[1].expectedVersion).toBe('2');
  expect(second[1].reason).toBe('请独立核对');
  expect(second[2]).not.toBe(first[2]);
});

it('shows the support reason after source revocation without a workflow link or write controls', async () => {
  writable = false;
  vi.mocked(readTicketWorkflows).mockResolvedValue({
    items: [{ ...link, available: false, workflow: null }],
    nextAfter: null,
  });
  render(
    <MemoryRouter>
      <SupportTicketWorkflows id={id} ticket={ticket} refresh={vi.fn()} />
    </MemoryRouter>,
  );
  await screen.findByText('关联流程当前不可查看');
  expect(screen.getByText('请独立核对')).toBeInTheDocument();
  expect(screen.queryByRole('link', { name: '在租户范围查看流程' })).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '发起人工流程' })).not.toBeInTheDocument();
  expect(readReviewOptions).not.toHaveBeenCalled();
});

it('loads older associations using the exact string cursor', async () => {
  vi.mocked(readTicketWorkflows)
    .mockResolvedValueOnce({ items: [link], nextAfter: '9007199254740997' })
    .mockResolvedValueOnce({ items: [{ ...link, id: '10' }], nextAfter: null });
  render(
    <MemoryRouter>
      <SupportTicketWorkflows id={id} ticket={ticket} refresh={vi.fn()} />
    </MemoryRouter>,
  );
  await screen.findByText(/实例 9007199254740995/);
  fireEvent.click(screen.getByRole('link', { name: '在租户范围查看流程' }));
  expect(clearScope).toHaveBeenCalledWith(undefined);
  fireEvent.click(screen.getByRole('button', { name: '较早流程' }));
  await waitFor(() =>
    expect(readTicketWorkflows).toHaveBeenLastCalledWith(id, '9007199254740997', expect.any(AbortSignal)),
  );
});
