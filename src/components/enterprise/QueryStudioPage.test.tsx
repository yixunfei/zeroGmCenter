import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { QueryStudioPage } from './EnterprisePages';
import { NoticeProvider } from '../../notifications';
import { AuthProvider } from '../../auth';
import {
  listQueryCatalog,
  listQueryDefinitions,
  runQuery,
  runSelfServiceQuery,
  saveQueryDefinition,
} from '../../enterpriseApi';

vi.mock('../../enterpriseApi', () => ({
  listQueryCatalog: vi.fn(),
  listQueryDefinitions: vi.fn(),
  listCommandDefinitions: vi.fn(),
  listCommandTasks: vi.fn(),
  listExportJobs: vi.fn(),
  listResourceDefinitions: vi.fn(),
  publishResourceDefinition: vi.fn(),
  previewCommand: vi.fn(),
  requestExport: vi.fn(),
  runSelfServiceQuery: vi.fn(),
  runQuery: vi.fn(),
  requestSelfServiceExport: vi.fn(),
  previewFederatedQuery: vi.fn(),
  runFederatedQuery: vi.fn(),
  saveQueryDefinition: vi.fn(),
  saveQueryView: vi.fn(),
}));
vi.mock('../../platformApi', () => ({
  getTenantProfile: vi.fn(),
  listEnvironments: vi.fn(),
  listGames: vi.fn(),
  listQuotas: vi.fn(),
  setQuota: vi.fn(),
  updateTenantProfile: vi.fn(),
  createEnvironment: vi.fn(),
  createGame: vi.fn(),
}));

const mockedCatalog = vi.mocked(listQueryCatalog);
const mockedDefinitions = vi.mocked(listQueryDefinitions);
const mockedRun = vi.mocked(runQuery);
const mockedSelfRun = vi.mocked(runSelfServiceQuery);
const mockedSave = vi.mocked(saveQueryDefinition);

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

const catalog = [
  {
    key: 'players',
    label: 'players',
    operators: ['EQ', 'NE', 'GT', 'LIKE', 'IN', 'IS_NULL', 'NOT_NULL'],
    fields: [
      { name: 'id', type: 'LONG', filterable: false, sortable: true, exportable: true, aggregatable: false },
      { name: 'nickname', type: 'STRING', filterable: true, sortable: true, exportable: true, aggregatable: false },
      { name: 'level', type: 'INT', filterable: true, sortable: true, exportable: true, aggregatable: true },
    ],
  },
];

describe('QueryStudioPage visual builder', () => {
  it('configures fields, filters, sorting, paging and cache without SQL or JSON', async () => {
    mockedCatalog.mockResolvedValue(catalog);
    mockedDefinitions.mockResolvedValue([]);
    mockedRun.mockResolvedValue({
      columns: ['id', 'nickname'],
      rows: [{ id: 1, nickname: 'neo' }],
      total: 1,
      page: 0,
      pageSize: 20,
      aggregates: [],
      cached: false,
    });
    mockedSave.mockResolvedValue({});

    render(
      <NoticeProvider>
        <AuthProvider>
          <QueryStudioPage />
        </AuthProvider>
      </NoticeProvider>,
    );

    fireEvent.change(await screen.findByLabelText('数据源实体'), { target: { value: 'players' } });
    fireEvent.click(screen.getAllByLabelText(/^nickname/)[0]);
    fireEvent.change(screen.getByLabelText('查询标识'), { target: { value: 'player-overview' } });
    fireEvent.change(screen.getByLabelText('查询名称'), { target: { value: '玩家概览' } });
    fireEvent.change(screen.getByLabelText('每页条数'), { target: { value: '50' } });

    fireEvent.click(screen.getByRole('button', { name: '添加条件' }));
    const filterRow = document.querySelector('.query-filter-row') as HTMLElement;
    fireEvent.change(filterRow.querySelectorAll('select')[0], { target: { value: 'level' } });
    fireEvent.change(screen.getByPlaceholderText('值'), { target: { value: '10' } });

    fireEvent.click(screen.getByRole('button', { name: '保存查询' }));
    await waitFor(() => expect(mockedSave).toHaveBeenCalled());
    const payload = mockedSave.mock.calls[0][0] as any;
    expect(payload.definition.fields).toContain('nickname');
    expect(payload.definition.pageSize).toBe(50);
    expect(payload.definition.filters[0]).toMatchObject({ field: 'level', value: '10' });
    expect(JSON.stringify(payload)).not.toContain('select ');

    expect(screen.queryByLabelText(/SQL/i)).toBeNull();
    expect(screen.queryByLabelText(/JSON/i)).toBeNull();
  });

  it('runs a saved query and renders paginated results with real totals', async () => {
    mockedCatalog.mockResolvedValue(catalog);
    mockedDefinitions.mockResolvedValue([
      {
        id: 1,
        queryKey: 'player-overview',
        name: '玩家概览',
        sourceKind: 'JPA',
        sourceRef: 'players',
        definitionJson: JSON.stringify({ fields: ['id', 'nickname'], pageSize: 20 }),
        status: 'PUBLISHED',
        version: 1,
      },
    ]);
    mockedSelfRun.mockResolvedValue({
      columns: ['id', 'nickname'],
      rows: [{ id: 1, nickname: 'neo' }],
      total: 40,
      page: 0,
      pageSize: 20,
      aggregates: [],
      cached: true,
    } as any);
    render(
      <NoticeProvider>
        <AuthProvider>
          <QueryStudioPage />
        </AuthProvider>
      </NoticeProvider>,
    );

    fireEvent.click(await screen.findByRole('button', { name: /玩家概览/ }));
    fireEvent.click(screen.getByRole('button', { name: '运行查询' }));
    expect(await screen.findByText('neo')).toBeTruthy();
    expect(screen.getByText(/共 40 条 · 缓存命中/)).toBeTruthy();
    expect(screen.getByText(/第 1 页/)).toBeTruthy();
  });
});
