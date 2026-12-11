import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { apiClient } from '../apiClient';
import { ExportApprovalsPage } from './ExportApprovalsPage';

vi.mock('../apiClient', () => ({ apiClient: vi.fn() }));
vi.mock('../auth', () => ({ useAuth: () => ({ user: { username: 'approver', tenantId: 1 } }) }));

const api = vi.mocked(apiClient);
const base = '/api/data-platform/approvals/pending?limit=25';
const row = {
  id: 12,
  owner: 'requester',
  gameId: 7,
  questionName: '玩家清单',
  format: 'CSV',
  pendingExpiresAt: null,
  pendingExpired: false,
};
const fingerprint = 'a'.repeat(64);
const reviewDetail = {
  id: row.id,
  name: row.questionName,
  owner: row.owner,
  approval: {
    state: 'PENDING',
    decidable: true,
    pendingExpired: false,
    fingerprint,
    factsComplete: true,
    valuesVisible: false,
    query: null,
  },
};

function PageTitle({ title, action }: { title: string; action?: ReactNode }) {
  return (
    <header>
      <h1>{title}</h1>
      {action}
    </header>
  );
}

describe('ExportApprovalsPage', () => {
  beforeEach(() => api.mockReset());
  afterEach(cleanup);

  it('uses server cursors, supports an empty next page and goes back to the first page', async () => {
    api.mockResolvedValueOnce({ data: { items: [row], hasMore: true, nextAfterId: 12 } });
    api.mockResolvedValueOnce({ data: { items: [], hasMore: false, nextAfterId: null } });
    api.mockResolvedValueOnce({ data: { items: [row], hasMore: false, nextAfterId: null } });
    render(<ExportApprovalsPage PageTitle={PageTitle} />);

    await screen.findByText('玩家清单');
    expect(api).toHaveBeenNthCalledWith(1, base, { signal: expect.any(AbortSignal) });
    fireEvent.click(screen.getByRole('button', { name: '下一页' }));
    await screen.findByText('本页暂无待审导出。');
    expect(api).toHaveBeenNthCalledWith(2, `${base}&afterId=12`, { signal: expect.any(AbortSignal) });
    fireEvent.click(screen.getByRole('button', { name: '上一页' }));
    await screen.findByText('玩家清单');
    expect(api).toHaveBeenNthCalledWith(3, base, { signal: expect.any(AbortSignal) });
  });

  it('renders frozen time buckets and withholds filter values when the server denies disclosure', async () => {
    api.mockResolvedValueOnce({ data: { items: [row], hasMore: false, nextAfterId: null } });
    api.mockResolvedValueOnce({
      data: {
        id: row.id,
        name: '冻结玩家清单',
        owner: row.owner,
        approval: {
          state: 'PENDING',
          factsComplete: false,
          valuesVisible: false,
          query: {
            fields: ['accountId'],
            filters: [{ field: 'server', operator: 'IN', candidates: ['private-server'], valueRedacted: false }],
            aggregation: {
              groups: ['createdAt'],
              timeBuckets: { createdAt: { unit: 'DAY', timeZone: 'Asia/Shanghai' } },
            },
            filterGroup: {
              logic: 'OR',
              groups: [
                {
                  logic: 'AND',
                  filters: [{ field: 'name', operator: 'EQ', value: 'private-name', valueRedacted: false }],
                },
              ],
            },
          },
        },
      },
    });
    render(<ExportApprovalsPage PageTitle={PageTitle} />);
    fireEvent.click(await screen.findByRole('button', { name: '查看详情' }));

    await screen.findByText('冻结玩家清单');
    expect(api).toHaveBeenNthCalledWith(2, '/api/data-platform/jobs/12', { signal: expect.any(AbortSignal) });
    expect(screen.getByText('导出字段 accountId')).toBeTruthy();
    expect(screen.getByText('分组 createdAt（按天，Asia/Shanghai）')).toBeTruthy();
    expect(screen.getByText('server IN 值已隐藏')).toBeTruthy();
    expect(screen.queryByText(/private-server/)).toBeNull();
    expect(screen.getByText('满足任一')).toBeTruthy();
    expect(screen.getByText('name EQ 值已隐藏')).toBeTruthy();
    expect(screen.queryByText(/private-name/)).toBeNull();
    expect(screen.getByText('该申请的审批事实不完整。')).toBeTruthy();
  });

  it('aborts a closed detail and ignores its late response', async () => {
    let complete: (data: unknown) => void = () => {};
    api.mockResolvedValueOnce({ data: { items: [row], hasMore: false, nextAfterId: null } });
    api.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          complete = resolve;
        }),
    );
    render(<ExportApprovalsPage PageTitle={PageTitle} />);
    fireEvent.click(await screen.findByRole('button', { name: '查看详情' }));
    const signal = api.mock.calls[1][1]?.signal;
    fireEvent.click(screen.getByRole('button', { name: '关闭详情' }));
    expect(signal?.aborted).toBe(true);
    await act(async () => complete({ data: { name: '迟到的详情' } }));
    expect(screen.queryByText('迟到的详情')).toBeNull();
  });

  it.each([true, false])('renders frozen relative time endpoints only with disclosure %s', async (valuesVisible) => {
    api.mockResolvedValueOnce({ data: { items: [row], hasMore: false, nextAfterId: null } });
    api.mockResolvedValueOnce({
      data: {
        ...reviewDetail,
        approval: {
          ...reviewDetail.approval,
          valuesVisible,
          query: {
            fields: ['created'],
            filters: [
              {
                field: 'created',
                operator: 'IN_RELATIVE_TIME',
                valueRedacted: false,
                relativeTime: { mode: 'ROLLING', unit: 'HOUR', amount: 1, timeZone: 'UTC' },
                bounds: { startInclusive: '2026-11-01T12:00:00Z', endExclusive: '2026-11-01T13:00:00Z' },
              },
            ],
          },
        },
      },
    });
    render(<ExportApprovalsPage PageTitle={PageTitle} />);
    fireEvent.click(await screen.findByRole('button', { name: '查看详情' }));
    await screen.findByText(
      valuesVisible
        ? 'created 相对时间 最近 1 小时 [2026-11-01T12:00:00Z, 2026-11-01T13:00:00Z)'
        : 'created 相对时间 值已隐藏',
    );
    if (!valuesVisible) expect(screen.queryByText(/2026-11-01/)).toBeNull();
  });

  it('sends only the reviewed fingerprint after confirmation and reloads the pending list', async () => {
    api.mockResolvedValueOnce({ data: { items: [row], hasMore: false, nextAfterId: null } });
    api.mockResolvedValueOnce({ data: reviewDetail });
    api.mockResolvedValueOnce({ data: { jobId: row.id, approvalState: 'APPROVED' } });
    api.mockResolvedValueOnce({ data: { items: [], hasMore: false, nextAfterId: null } });
    render(<ExportApprovalsPage PageTitle={PageTitle} />);
    fireEvent.click(await screen.findByRole('button', { name: '查看详情' }));
    fireEvent.click(await screen.findByRole('button', { name: '通过' }));
    expect(api).toHaveBeenCalledTimes(2);
    fireEvent.click(screen.getByRole('button', { name: '确认通过' }));

    await screen.findByText('已通过导出申请。');
    expect(api).toHaveBeenNthCalledWith(3, '/api/data-platform/jobs/12/approve', {
      method: 'POST',
      body: JSON.stringify({ approvalFingerprint: fingerprint }),
    });
    expect(api).toHaveBeenNthCalledWith(4, base, { signal: expect.any(AbortSignal) });
  });

  it('requires a fresh detail after a conflicting decision and does not retry the write', async () => {
    api.mockResolvedValueOnce({ data: { items: [row], hasMore: false, nextAfterId: null } });
    api.mockResolvedValueOnce({ data: reviewDetail });
    api.mockRejectedValueOnce(Object.assign(new Error('internal diagnostic'), { status: 409 }));
    api.mockResolvedValueOnce({
      data: {
        ...reviewDetail,
        approval: { ...reviewDetail.approval, state: 'APPROVED', decidable: false },
      },
    });
    render(<ExportApprovalsPage PageTitle={PageTitle} />);
    fireEvent.click(await screen.findByRole('button', { name: '查看详情' }));
    fireEvent.click(await screen.findByRole('button', { name: '拒绝' }));
    fireEvent.click(screen.getByRole('button', { name: '确认拒绝' }));

    await screen.findByText('申请已发生变化，请重新读取详情。');
    expect(screen.queryByText('internal diagnostic')).toBeNull();
    expect(api).toHaveBeenNthCalledWith(3, '/api/data-platform/jobs/12/reject', {
      method: 'POST',
      body: JSON.stringify({ approvalFingerprint: fingerprint }),
    });
    fireEvent.click(screen.getByRole('button', { name: '重新读取详情' }));
    await screen.findByText('已通过');
    expect(api).toHaveBeenNthCalledWith(4, '/api/data-platform/jobs/12', { signal: expect.any(AbortSignal) });
    expect(screen.queryByRole('button', { name: '拒绝' })).toBeNull();
  });

  it('does not offer a decision to the requester', async () => {
    api.mockResolvedValueOnce({ data: { items: [row], hasMore: false, nextAfterId: null } });
    api.mockResolvedValueOnce({ data: { ...reviewDetail, owner: 'approver' } });
    render(<ExportApprovalsPage PageTitle={PageTitle} />);
    fireEvent.click(await screen.findByRole('button', { name: '查看详情' }));
    await screen.findByText('请由其他审批人处理此申请。');
    expect(screen.queryByRole('button', { name: '通过' })).toBeNull();
  });
});
