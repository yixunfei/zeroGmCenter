import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ServerManagementPage } from './ServerManagementPage';
import { NoticeProvider } from '../notifications';
import { AuthProvider } from '../auth';
import { ScopeProvider } from '../scope';
import { listServers, saveServer } from '../enterpriseApi';
import { listGames, listEnvironments } from '../platformApi';
import { listAdmin } from '../adminApi';

vi.mock('../enterpriseApi', () => ({
  listServers: vi.fn(),
  listCommandDefinitions: vi.fn().mockResolvedValue([]),
  previewServerBindings: vi.fn(),
  serverBindingLabels: {
    primaryDataSourceId: '主数据源',
    backupDataSourceId: '备用数据源',
    primaryApiBindingId: '主探测 API',
    backupApiBindingId: '备用探测 API',
  },
  saveServer: vi.fn(),
  setServerStatus: vi.fn(),
  setServerRecommended: vi.fn(),
  setServerOrder: vi.fn(),
  checkServerHealth: vi.fn(),
  toggleServer: vi.fn(),
}));
vi.mock('../platformApi', () => ({ listGames: vi.fn(), listEnvironments: vi.fn() }));
vi.mock('../adminApi', () => ({ listAdmin: vi.fn() }));

afterEach(() => cleanup());

describe('ServerManagementPage', () => {
  it('creates a server with bindings, tags and recommendation without JSON', async () => {
    vi.mocked(listServers).mockResolvedValue([]);
    vi.mocked(listGames).mockResolvedValue([]);
    vi.mocked(listEnvironments).mockResolvedValue([]);
    vi.mocked(listAdmin).mockResolvedValue([]);
    vi.mocked(saveServer).mockResolvedValue({});
    render(
      <NoticeProvider>
        <AuthProvider>
          <ScopeProvider>
            <ServerManagementPage />
          </ScopeProvider>
        </AuthProvider>
      </NoticeProvider>,
    );
    fireEvent.change(await screen.findByPlaceholderText('亚服-01'), { target: { value: '亚服-01' } });
    fireEvent.change(screen.getByPlaceholderText('Asia Pacific'), { target: { value: 'Asia' } });
    fireEvent.change(screen.getByPlaceholderText('推荐,新服,活动'), { target: { value: '推荐,新服' } });
    fireEvent.click(screen.getByLabelText('推荐服务器'));
    fireEvent.click(screen.getByRole('button', { name: '创建服务器' }));
    await waitFor(() => expect(saveServer).toHaveBeenCalled());
    expect((vi.mocked(saveServer).mock.calls[0][0] as any).tags).toEqual(['推荐', '新服']);
    expect(screen.queryByLabelText(/JSON/i)).toBeNull();
  });
});
