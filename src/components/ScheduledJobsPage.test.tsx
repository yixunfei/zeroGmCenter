import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ScheduledJobsPage } from './ScheduledJobsPage';
import { NoticeProvider } from '../notifications';
import { AuthProvider } from '../auth';
import { apiClient } from '../apiClient';
import { listQueryDefinitions, listCommandDefinitions } from '../enterpriseApi';
import { listGames, listEnvironments } from '../platformApi';

vi.mock('../apiClient', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../apiClient')>()),
  apiClient: vi.fn(),
}));
vi.mock('../enterpriseApi', () => ({ listQueryDefinitions: vi.fn(), listCommandDefinitions: vi.fn() }));
vi.mock('../platformApi', () => ({ listGames: vi.fn(), listEnvironments: vi.fn() }));

const client = vi.mocked(apiClient);

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

describe('ScheduledJobsPage', () => {
  it('configures and saves a scheduled query without JSON', async () => {
    client.mockResolvedValue({ data: [] } as any);
    vi.mocked(listQueryDefinitions).mockResolvedValue([
      {
        id: 1,
        queryKey: 'daily-report',
        name: '每日报表',
        sourceKind: 'JPA',
        sourceRef: 'players',
        definitionJson: '{}',
        status: 'PUBLISHED',
        version: 1,
      },
    ]);
    vi.mocked(listCommandDefinitions).mockResolvedValue([]);
    vi.mocked(listGames).mockResolvedValue([]);
    vi.mocked(listEnvironments).mockResolvedValue([]);
    render(
      <NoticeProvider>
        <AuthProvider>
          <ScheduledJobsPage />
        </AuthProvider>
      </NoticeProvider>,
    );
    fireEvent.change(await screen.findByPlaceholderText('daily-player-report'), { target: { value: 'daily-report' } });
    fireEvent.change(screen.getByPlaceholderText('每日玩家报表'), { target: { value: '每日报表任务' } });
    fireEvent.change(screen.getByLabelText('目标配置'), { target: { value: 'daily-report' } });
    fireEvent.click(screen.getByRole('button', { name: '每天 09:00' }));
    fireEvent.click(screen.getByLabelText('失败告警'));
    fireEvent.click(screen.getByLabelText('执行前需要审批'));
    fireEvent.click(screen.getByRole('button', { name: '创建任务' }));
    await waitFor(() =>
      expect(client).toHaveBeenCalledWith('/api/scheduled-jobs', expect.objectContaining({ method: 'POST' })),
    );
    const request = client.mock.calls.find(
      ([path, options]) => path === '/api/scheduled-jobs' && (options as any)?.method === 'POST',
    )?.[1] as any;
    const body = JSON.parse(request.body);
    expect(body.taskType).toBe('QUERY_REFRESH');
    expect(body.notifyOnFailure).toBe(true);
    expect(body.approvalRequired).toBe(true);
    expect(body.cronExpression).toBe('0 0 9 * * *');
    expect(body).not.toHaveProperty('definitionJson');
  });

  it('renders run history and enable controls', async () => {
    client.mockImplementation(async (path: any) =>
      path === '/api/scheduled-jobs'
        ? ({
            data: [
              {
                id: 4,
                jobKey: 'job',
                name: '任务',
                taskType: 'QUERY_REFRESH',
                targetRef: 'q',
                cronExpression: '0 */5 * * * *',
                timezone: 'UTC',
                enabled: true,
                nextRunAt: '2026-09-15T01:00:00Z',
              },
            ],
          } as any)
        : ({
            data: [{ id: 9, status: 'FAILED', attemptCount: 3, triggeredBy: 'scheduler', errorSummary: '超时' }],
          } as any),
    );
    vi.mocked(listQueryDefinitions).mockResolvedValue([]);
    vi.mocked(listCommandDefinitions).mockResolvedValue([]);
    vi.mocked(listGames).mockResolvedValue([]);
    vi.mocked(listEnvironments).mockResolvedValue([]);
    render(
      <NoticeProvider>
        <AuthProvider>
          <ScheduledJobsPage />
        </AuthProvider>
      </NoticeProvider>,
    );
    fireEvent.click(await screen.findByRole('button', { name: /历史\/编辑/ }));
    expect(await screen.findByText('超时')).toBeTruthy();
    expect(screen.getByText('FAILED')).toBeTruthy();
  });
});
