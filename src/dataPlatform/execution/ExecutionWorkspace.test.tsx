import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { ExecutionWorkspace } from './ExecutionWorkspace';
import { downloadText } from '../../download';
import { exportContent, listJobs, type Job } from './api';

vi.mock('./api', async (original) => ({
  ...(await original<typeof import('./api')>()),
  listJobs: vi.fn(),
  exportContent: vi.fn(),
}));
vi.mock('../../download', () => ({ downloadText: vi.fn() }));
vi.mock('../../scope', () => ({ useScope: () => ({ gameId: 1 }) }));
vi.mock('../../auth', () => ({
  useAuth: () => ({ user: {} }),
  hasPermission: (_user: unknown, permission: string) => permission === 'export:download',
}));
vi.mock('../../notifications', () => ({ useNotice: () => ({ error: vi.fn() }) }));

afterEach(cleanup);

const queuedJob: Job = {
  id: 1,
  name: '待审申请',
  questionId: 1,
  scheduleId: null,
  status: 'QUEUED',
  approvalState: 'PENDING',
  attempts: 0,
  rowCount: 0,
  byteCount: 0,
  failure: null,
  consistency: null,
  createdAt: '2026-11-12T00:00:00Z',
  finishedAt: null,
  expiresAt: null,
};

it('distinguishes approval from execution and keeps terminal state after cancellation', async () => {
  vi.mocked(listJobs).mockResolvedValue({
    page: 0,
    hasMore: false,
    items: [
      queuedJob,
      { ...queuedJob, id: 2, name: '已批准申请', approvalState: 'APPROVED' },
      { ...queuedJob, id: 3, name: '已取消申请', status: 'CANCELLED' },
    ],
  });
  render(<ExecutionWorkspace />);
  const cards = await screen.findAllByRole('article');
  expect(within(cards[0]).getByText('等待审批')).toBeTruthy();
  expect(within(cards[1]).getByText('等待执行')).toBeTruthy();
  expect(within(cards[2]).getByText('已取消')).toBeTruthy();
});

it('downloads a JSON artifact with its saved format and media type', async () => {
  vi.mocked(listJobs).mockResolvedValue({
    page: 0,
    hasMore: false,
    items: [
      {
        ...queuedJob,
        id: 5,
        status: 'SUCCEEDED',
        format: 'JSON',
        expiresAt: new Date(Date.now() + 60_000).toISOString(),
      },
    ],
  });
  vi.mocked(exportContent).mockResolvedValue('[{"name":"alpha"}]');
  render(<ExecutionWorkspace />);
  fireEvent.click(await screen.findByRole('button', { name: '下载 JSON' }));
  expect(exportContent).toHaveBeenCalledWith(5, 'JSON');
  await waitFor(() =>
    expect(downloadText).toHaveBeenCalledWith(
      '[{"name":"alpha"}]',
      'dataset-export-5.json',
      'application/json;charset=utf-8',
    ),
  );
});
