import { fireEvent, render, screen, waitFor, cleanup } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ResourceAdmin } from './ResourceAdmin';
import { AuthProvider } from '../auth';
import { NoticeProvider } from '../notifications';
import { listAdmin } from '../adminApi';

vi.mock('../adminApi', () => ({
  deleteAdmin: vi.fn(),
  listAdmin: vi.fn(),
  publishAdmin: vi.fn(),
  saveAdmin: vi.fn(),
  testConnection: vi.fn(),
  toggleAdmin: vi.fn(),
}));

const mockedListAdmin = vi.mocked(listAdmin);

afterEach(() => cleanup());

beforeEach(() => {
  mockedListAdmin.mockImplementation(async (resource) => {
    if (resource === 'integrations') return [{ id: 11, name: 'Production Gateway', status: 'ACTIVE' }];
    if (resource === 'secrets') return [{ id: 7, name: 'Game API token', status: 'CONFIGURED' }];
    if (resource === 'api-definitions')
      return [{ id: 23, name: 'Player lookup', moduleKey: 'players.get', status: 'PUBLISHED' }];
    return [];
  });
});

describe('ResourceAdmin reference selectors', () => {
  it('searches and selects secretReferenceId by name instead of typing an id', async () => {
    render(
      <NoticeProvider>
        <AuthProvider>
          <ResourceAdmin resource="integrations" />
        </AuthProvider>
      </NoticeProvider>,
    );

    const search = await screen.findByLabelText('密钥引用搜索');
    fireEvent.change(search, { target: { value: 'Game API' } });
    const selector = screen.getByLabelText('密钥引用') as HTMLSelectElement;

    expect(screen.getByRole('option', { name: /Game API token/ })).toBeTruthy();
    fireEvent.change(selector, { target: { value: '7' } });
    expect(selector.value).toBe('7');
    expect(screen.queryByRole('option', { name: /Production Gateway/ })).toBeNull();
  });

  it('searches and selects connectionId for data sources', async () => {
    render(
      <NoticeProvider>
        <AuthProvider>
          <ResourceAdmin resource="data-sources" />
        </AuthProvider>
      </NoticeProvider>,
    );

    const search = await screen.findByLabelText('远程连接搜索');
    fireEvent.change(search, { target: { value: 'Production' } });
    const selector = screen
      .getAllByLabelText('远程连接')
      .find((element) => element.tagName === 'SELECT') as HTMLSelectElement;

    expect(screen.getByRole('option', { name: /Production Gateway/ })).toBeTruthy();
    fireEvent.change(selector, { target: { value: '11' } });
    expect(selector.value).toBe('11');
  });

  it('searches and selects apiDefinitionId for parameters', async () => {
    render(
      <NoticeProvider>
        <AuthProvider>
          <ResourceAdmin resource="parameters" />
        </AuthProvider>
      </NoticeProvider>,
    );

    const search = await screen.findByLabelText('API 定义搜索');
    fireEvent.change(search, { target: { value: 'players.get' } });
    const selector = screen
      .getAllByLabelText('API 定义')
      .find((element) => element.tagName === 'SELECT') as HTMLSelectElement;

    expect(screen.getByRole('option', { name: /Player lookup/ })).toBeTruthy();
    fireEvent.change(selector, { target: { value: '23' } });
    expect(selector.value).toBe('23');
  });
});

describe('ResourceAdmin empty state', () => {
  it('shows an actionable create prompt when the resource list is empty', async () => {
    mockedListAdmin.mockResolvedValue([]);
    render(
      <NoticeProvider>
        <AuthProvider>
          <ResourceAdmin resource="secrets" />
        </AuthProvider>
      </NoticeProvider>,
    );

    expect(await screen.findByText('还没有密钥管理。')).toBeTruthy();
    const create = screen.getByRole('button', { name: /立即创建/ });
    fireEvent.click(create);
    expect(screen.getByRole('heading', { name: '创建配置' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: /^保存/ })).toBeNull();
  });
});
