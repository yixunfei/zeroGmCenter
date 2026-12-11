import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { ExportsPage } from './ExportsPage';
import { NoticeProvider } from '../../notifications';
import { listExportJobs, downloadExport, approveExport } from '../../enterpriseApi';
import { downloadText } from '../../download';

vi.mock('../../auth', async (original) => ({
  ...(await original<typeof import('../../auth')>()),
  useAuth: () => ({ user: { username: 'bob', role: 'ADMIN' }, loading: false }),
}));
vi.mock('../../enterpriseApi', () => ({
  listExportJobs: vi.fn(),
  downloadExport: vi.fn(),
  approveExport: vi.fn(),
  rejectExport: vi.fn(),
  requestExport: vi.fn(),
}));
vi.mock('../../download', () => ({ downloadText: vi.fn() }));
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

it('downloads authenticated content using the actual format', async () => {
  vi.mocked(listExportJobs).mockResolvedValue([
    { id: 1, queryKey: 'players', status: 'SUCCEEDED', format: 'JSON' },
  ] as never);
  vi.mocked(downloadExport).mockResolvedValue('{"rows":[]}');
  render(
    <NoticeProvider>
      <ExportsPage />
    </NoticeProvider>,
  );
  fireEvent.click(await screen.findByRole('button', { name: '下载 JSON' }));
  await waitFor(() => expect(downloadText).toHaveBeenCalledWith('{"rows":[]}', 'export-1.json', 'application/json'));
  expect(downloadExport).toHaveBeenCalledWith(1);
});

it('exposes approval for another requester and reloads after approval', async () => {
  vi.mocked(listExportJobs).mockResolvedValue([
    { id: 2, queryKey: 'players', status: 'PENDING_APPROVAL', requestedBy: 'alice' },
  ] as never);
  render(
    <NoticeProvider>
      <ExportsPage />
    </NoticeProvider>,
  );
  fireEvent.click(await screen.findByRole('button', { name: '批准' }));
  await waitFor(() => expect(approveExport).toHaveBeenCalledWith(2));
  await waitFor(() => expect(listExportJobs).toHaveBeenCalledTimes(2));
});
