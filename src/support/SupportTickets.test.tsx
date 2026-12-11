import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { SupportTicketCreatePage } from './SupportTicketsPage';
import { SupportTicketDetailPage } from './SupportTicketDetailPage';
import { readEvidence } from './supportEvidenceApi';
import {
  changeTicket,
  createTicket,
  readEntries,
  readTicket,
  readTicketWorkflows,
  type TicketDetail,
} from './supportApi';

let writable = true;
vi.mock('../auth', () => ({
  useAuth: () => ({ user: { username: 'operator', tenantId: 1, permissions: [] } }),
  hasPermission: (_user: unknown, key: string) => writable || !['support:write'].includes(key),
}));
vi.mock('../scope', () => ({ useScope: () => ({}) }));
vi.mock('./supportEvidenceApi', async (original) => ({
  ...(await original<typeof import('./supportEvidenceApi')>()),
  readEvidence: vi.fn(),
}));
vi.mock('./supportApi', async (original) => ({
  ...(await original<typeof import('./supportApi')>()),
  createTicket: vi.fn(),
  changeTicket: vi.fn(),
  readTicket: vi.fn(),
  readEntries: vi.fn(),
  readTicketWorkflows: vi.fn(),
}));

const detail: TicketDetail = {
  ticket: {
    id: '12',
    title: '订单反馈',
    version: '0',
    status: 'OPEN',
    createdBy: 'owner',
    createdAt: '2026-11-27T00:00:00Z',
    updatedAt: '2026-11-27T00:00:00Z',
  },
  description: '等待处理',
  links: [{ kind: 'ORDER', available: false, record: {} }],
};
beforeEach(() => {
  writable = true;
  vi.resetAllMocks();
  vi.mocked(readEntries).mockResolvedValue({ items: [], nextAfter: null });
  vi.mocked(readTicket).mockResolvedValue(detail);
  vi.mocked(readTicketWorkflows).mockResolvedValue({ items: [], nextAfter: null });
  vi.mocked(readEvidence).mockResolvedValue({
    items: [],
    nextAfter: null,
    limits: { maxFileBytes: 2097152, maxFilesPerTicket: 32, maxTicketBytes: 16777216, maxTenantBytes: 134217728 },
  });
});
afterEach(cleanup);

function createPage() {
  render(
    <MemoryRouter initialEntries={['/support-tickets/new?playerId=9007199254740993&order=中文订单']}>
      <Routes>
        <Route path="/support-tickets/new" element={<SupportTicketCreatePage />} />
        <Route path="/support-tickets/:id" element={<p>已进入工单详情</p>} />
      </Routes>
    </MemoryRouter>,
  );
}
function detailPage() {
  render(
    <MemoryRouter initialEntries={['/support-tickets/12']}>
      <Routes>
        <Route path="/support-tickets/:id" element={<SupportTicketDetailPage />} />
      </Routes>
    </MemoryRouter>,
  );
}

it('keeps exact ID and order text, blocks duplicate clicks and reuses an unknown-result retry key', async () => {
  let fail!: (error: Error) => void;
  vi.mocked(createTicket)
    .mockReturnValueOnce(
      new Promise((_resolve, reject) => {
        fail = reject;
      }),
    )
    .mockResolvedValueOnce(detail);
  createPage();
  fireEvent.change(screen.getByLabelText('标题'), { target: { value: '订单反馈' } });
  fireEvent.click(screen.getByRole('button', { name: '确认建立工单' }));
  fireEvent.click(screen.getByRole('button', { name: '正在建立…' }));
  expect(createTicket).toHaveBeenCalledTimes(1);
  const [body, key] = vi.mocked(createTicket).mock.calls[0];
  expect(body.playerId).toBe('9007199254740993');
  expect(body.orderTransactionId).toBe('中文订单');
  fail(new Error('连接中断，请核对后重试'));
  await screen.findByRole('alert');
  fireEvent.click(screen.getByRole('button', { name: '确认建立工单' }));
  await screen.findByText('已进入工单详情');
  expect(vi.mocked(createTicket).mock.calls[1][1]).toBe(key);
});

it('preserves a conflict draft while reloading the actual version before the next attempt', async () => {
  vi.mocked(changeTicket)
    .mockRejectedValueOnce(Object.assign(new Error('工单已更新'), { status: 409 }))
    .mockResolvedValueOnce({
      ticket: { ...detail.ticket, version: '2' },
      entry: {
        id: '8',
        actor: 'operator',
        body: '保留输入',
        fromStatus: null,
        toStatus: null,
        createdAt: detail.ticket.createdAt,
      },
    });
  vi.mocked(readTicket)
    .mockResolvedValueOnce(detail)
    .mockResolvedValue({ ...detail, ticket: { ...detail.ticket, version: '1' } });
  detailPage();
  await screen.findByText('订单反馈');
  fireEvent.change(screen.getByLabelText('处理记录或状态变更原因'), { target: { value: '保留输入' } });
  fireEvent.click(screen.getByRole('button', { name: '保存处理记录' }));
  await screen.findByText('工单已更新');
  await waitFor(() => expect(screen.getByLabelText('处理记录或状态变更原因')).toBeTruthy());
  expect((screen.getByLabelText('处理记录或状态变更原因') as HTMLTextAreaElement).value).toBe('保留输入');
  fireEvent.click(screen.getByRole('button', { name: '保存处理记录' }));
  await waitFor(() => expect(changeTicket).toHaveBeenCalledTimes(2));
  expect(vi.mocked(changeTicket).mock.calls.map((call) => call[1].expectedVersion)).toEqual(['0', '1']);
  expect(vi.mocked(changeTicket).mock.calls[0][2]).not.toBe(vi.mocked(changeTicket).mock.calls[1][2]);
});

it('shows unavailable linked facts without a write form to a read-only operator', async () => {
  writable = false;
  detailPage();
  await screen.findByText('关联记录当前不可查看');
  expect(screen.queryByLabelText('处理记录或状态变更原因')).toBeNull();
  expect(screen.queryByRole('button', { name: '保存处理记录' })).toBeNull();
  expect(changeTicket).not.toHaveBeenCalled();
});

it('rejects malformed IDs and prevents a read-only create action', () => {
  createPage();
  fireEvent.change(screen.getByLabelText(/^玩家 ID/), { target: { value: '9223372036854775808' } });
  fireEvent.change(screen.getByLabelText('标题'), { target: { value: '反馈' } });
  fireEvent.click(screen.getByRole('button', { name: '确认建立工单' }));
  expect(screen.getByRole('alert').textContent).toContain('正确的玩家 ID');
  expect(createTicket).not.toHaveBeenCalled();
  cleanup();
  writable = false;
  createPage();
  expect(screen.getByRole('alert').textContent).toContain('没有建立工单的权限');
});
