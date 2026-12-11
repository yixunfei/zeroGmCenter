import { cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { DataSourceEnterprisePanel } from './DataSourceEnterprisePanel';
import { NoticeProvider } from '../notifications';
import { ScopeProvider } from '../scope';
import { AuthProvider } from '../auth';
import { listAdmin, getDataSourceConnectors, listDataSourceRoutes } from '../adminApi';

vi.mock('../adminApi', () => ({
  listAdmin: vi.fn(),
  getDataSourceConnectors: vi.fn(),
  listDataSourceRoutes: vi.fn(),
  saveDataSourceRoute: vi.fn(),
  testDataSourceRoute: vi.fn(),
  toggleDataSourceRoute: vi.fn(),
  deleteDataSourceRoute: vi.fn(),
}));
vi.mock('../platformApi', () => ({ listGames: vi.fn(async () => []), listEnvironments: vi.fn(async () => []) }));

const mockedListAdmin = vi.mocked(listAdmin);
const mockedConnectors = vi.mocked(getDataSourceConnectors);
const mockedRoutes = vi.mocked(listDataSourceRoutes);

afterEach(() => cleanup());

describe('DataSourceEnterprisePanel', () => {
  it('shows connector availability and unavailable guidance', async () => {
    mockedListAdmin.mockResolvedValue([
      { id: 1, name: 'Mongo source', sourceType: 'SQL_READONLY', databaseType: 'MONGODB', enabled: true },
    ]);
    mockedConnectors.mockResolvedValue([
      {
        databaseType: 'MYSQL',
        displayName: 'MySQL',
        availability: 'AVAILABLE',
        status: 'READ_ONLY',
        protocol: 'JDBC',
        readOnly: true,
        healthCheck: true,
        reason: '',
      },
      {
        databaseType: 'MONGODB',
        displayName: 'MongoDB',
        availability: 'UNAVAILABLE',
        status: 'UNAVAILABLE',
        protocol: 'MONGODB',
        readOnly: true,
        healthCheck: false,
        reason: '当前构建未安装受控连接器或驱动',
      },
    ]);
    mockedRoutes.mockResolvedValue([]);
    render(
      <NoticeProvider>
        <AuthProvider>
          <ScopeProvider>
            <DataSourceEnterprisePanel />
          </ScopeProvider>
        </AuthProvider>
      </NoticeProvider>,
    );
    expect(await screen.findByText('MongoDB')).toBeTruthy();
    expect(screen.getAllByText(/未安装/).length).toBeGreaterThan(0);
    await waitFor(() => expect(screen.getByText(/当前构建未安装受控连接器/)).toBeTruthy());
  });
});
