import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { NoticeProvider } from '../../notifications';
import { apiClient } from '../../apiClient';
import { ConnectorsPage } from './ConnectorsPage';
import { SecurityGovernancePage } from './SecurityGovernancePage';
import { WorkflowStudioPage } from './WorkflowStudioPage';

const state = vi.hoisted(() => ({ role: 'ADMIN' }));
vi.mock('../../auth', async (original) => ({
  ...(await original<typeof import('../../auth')>()),
  useAuth: () => ({
    user: { username: 'reviewer', role: state.role, permissions: ['connector:read'] },
    loading: false,
  }),
}));
vi.mock('../../apiClient', () => ({ apiClient: vi.fn() }));
beforeEach(() => {
  state.role = 'ADMIN';
  vi.mocked(apiClient).mockResolvedValue({ data: [] });
});
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  vi.restoreAllMocks();
});

it('saves connector configuration through the existing endpoint', async () => {
  render(
    <NoticeProvider>
      <ConnectorsPage />
    </NoticeProvider>,
  );
  await waitFor(() =>
    expect((screen.getByRole('button', { name: '保存连接器' }) as HTMLButtonElement).disabled).toBe(false),
  );
  fireEvent.change(screen.getByLabelText('绑定标识'), { target: { value: 'test-binding' } });
  fireEvent.change(screen.getByLabelText('连接器标识'), { target: { value: 'test-connector' } });
  fireEvent.change(screen.getByLabelText('服务地址'), { target: { value: 'https://example.invalid/worker' } });
  fireEvent.click(screen.getByRole('button', { name: '保存连接器' }));
  await waitFor(() =>
    expect(apiClient).toHaveBeenCalledWith('/api/connectors', {
      method: 'POST',
      body: JSON.stringify({
        bindingKey: 'test-binding',
        connectorKey: 'test-connector',
        endpointUrl: 'https://example.invalid/worker',
        protocol: 'HTTP',
      }),
    }),
  );
});

it('does not offer connector editing to a reader', async () => {
  state.role = 'VIEWER';
  render(
    <NoticeProvider>
      <ConnectorsPage />
    </NoticeProvider>,
  );
  await screen.findByText('暂无连接器');
  expect(screen.queryByRole('button', { name: '保存连接器' })).toBeNull();
});

it('saves field masking and export permission choices', async () => {
  render(
    <NoticeProvider>
      <SecurityGovernancePage />
    </NoticeProvider>,
  );
  await waitFor(() =>
    expect((screen.getByRole('button', { name: '保存字段策略' }) as HTMLButtonElement).disabled).toBe(false),
  );
  fireEvent.change(screen.getByLabelText('资源标识'), { target: { value: 'players' } });
  fireEvent.change(screen.getByLabelText('字段名称'), { target: { value: 'accountId' } });
  fireEvent.change(screen.getByLabelText('导出所需权限'), { target: { value: 'players:export' } });
  fireEvent.click(screen.getByRole('button', { name: '保存字段策略' }));
  await waitFor(() =>
    expect(apiClient).toHaveBeenCalledWith(
      '/api/security/fields',
      expect.objectContaining({
        method: 'PUT',
        body: JSON.stringify({
          resourceKind: 'players',
          fieldName: 'accountId',
          classification: 'PII',
          masked: true,
          maskPattern: 'FULL',
          exportPermission: 'players:export',
        }),
      }),
    ),
  );
});

it('loads workflow instances and submits a reasoned approval', async () => {
  vi.mocked(apiClient).mockImplementation(
    async (path) =>
      ({
        data:
          path === '/api/workflows'
            ? [
                {
                  id: 9,
                  businessType: 'release',
                  businessKey: 'v1',
                  status: 'PENDING',
                  actor: 'author',
                  definitionVersion: 1,
                },
              ]
            : [],
      }) as never,
  );
  vi.spyOn(window, 'prompt').mockReturnValue('已核对发布范围');
  render(
    <NoticeProvider>
      <WorkflowStudioPage />
    </NoticeProvider>,
  );
  fireEvent.click(await screen.findByRole('button', { name: '批准' }));
  await waitFor(() =>
    expect(apiClient).toHaveBeenCalledWith('/api/workflows/9/approve', {
      method: 'POST',
      body: JSON.stringify({ reason: '已核对发布范围' }),
    }),
  );
});
