import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { ScopeProvider, useScope } from './scope';
import { getScopeSelection, setScopeSelection } from './scopeStore';
import { listGames, listEnvironments } from './platformApi';

const auth = vi.hoisted(() => ({
  user: null as null | { username: string; tenantId: number; role: string; permissions: string[] },
  loading: false,
}));
vi.mock('./auth', async (original) => ({ ...(await original<typeof import('./auth')>()), useAuth: () => auth }));
vi.mock('./platformApi', () => ({ listGames: vi.fn(), listEnvironments: vi.fn() }));

function Selection() {
  const scope = useScope();
  return (
    <>
      <span>
        {scope.gameId ?? 'none'}:{scope.environmentId ?? 'none'}
      </span>
      <button onClick={() => scope.setGameId(2)}>switch</button>
      <button onClick={() => void scope.refresh()}>refresh</button>
      <span>{scope.games.length} games</span>
    </>
  );
}
beforeEach(() => {
  auth.user = { username: 'alice', tenantId: 1, role: 'OPERATOR', permissions: ['config:read'] };
  localStorage.clear();
  vi.mocked(listGames).mockResolvedValue([{ id: 1 }, { id: 2 }] as never);
  vi.mocked(listEnvironments).mockResolvedValue([
    { id: 10, gameId: 1 },
    { id: 20, gameId: 2 },
  ] as never);
});
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  setScopeSelection({});
});

it('restores persisted selection only after catalogs load and clears environment on game change', async () => {
  localStorage.setItem('gmweb.scope:1:alice', JSON.stringify({ gameId: 1, environmentId: 10 }));
  render(
    <ScopeProvider>
      <Selection />
    </ScopeProvider>,
  );
  await screen.findByText('1:10');
  expect(getScopeSelection()).toEqual({ gameId: 1, environmentId: 10 });
  fireEvent.click(screen.getByText('switch'));
  expect(getScopeSelection()).toEqual({ gameId: 2 });
  expect(screen.getByText('2:none')).toBeTruthy();
});

it('reloads catalogs when a different account signs in without inheriting its scope', async () => {
  localStorage.setItem('gmweb.scope:1:alice', JSON.stringify({ gameId: 1, environmentId: 10 }));
  const view = render(
    <ScopeProvider>
      <Selection />
    </ScopeProvider>,
  );
  await screen.findByText('1:10');
  auth.user = { username: 'bob', tenantId: 2, role: 'OPERATOR', permissions: ['config:read'] };
  view.rerender(
    <ScopeProvider>
      <Selection />
    </ScopeProvider>,
  );
  await screen.findByText('none:none');
  expect(getScopeSelection()).toEqual({ gameId: undefined, environmentId: undefined });
  expect(listGames).toHaveBeenCalledTimes(2);
});

it('does not request authenticated catalogs before login', async () => {
  auth.user = null;
  render(
    <ScopeProvider>
      <Selection />
    </ScopeProvider>,
  );
  await waitFor(() => expect(screen.getByText('none:none')).toBeTruthy());
  expect(listGames).not.toHaveBeenCalled();
});

it('refreshes newly created games without losing the selected project', async () => {
  localStorage.setItem('gmweb.scope:1:alice', JSON.stringify({ gameId: 1, environmentId: 10 }));
  render(
    <ScopeProvider>
      <Selection />
    </ScopeProvider>,
  );
  await screen.findByText('1:10');
  vi.mocked(listGames).mockResolvedValue([{ id: 1 }, { id: 2 }, { id: 3 }] as never);
  fireEvent.click(screen.getByText('refresh'));
  await screen.findByText('3 games');
  expect(getScopeSelection()).toEqual({ gameId: 1, environmentId: 10 });
});

it('does not request configuration catalogs for a workflow-only reader or reuse stored headers', async () => {
  auth.user = { username: 'alice', tenantId: 1, role: 'VIEWER', permissions: ['workflow:read'] };
  localStorage.setItem('gmweb.scope:1:alice', JSON.stringify({ gameId: 1, environmentId: 10 }));
  setScopeSelection({ gameId: 999, environmentId: 998 });
  render(
    <ScopeProvider>
      <Selection />
    </ScopeProvider>,
  );
  await screen.findByText(/games$/);
  expect(listGames).not.toHaveBeenCalled();
  expect(listEnvironments).not.toHaveBeenCalled();
  expect(screen.getByText('0 games')).toBeTruthy();
  expect(getScopeSelection()).toEqual({});
  fireEvent.click(screen.getByText('refresh'));
  fireEvent.click(screen.getByText('switch'));
  expect(listGames).not.toHaveBeenCalled();
  expect(getScopeSelection().gameId).toBeUndefined();
});

it('clears catalogs when the same account loses configuration read and reloads them only after restoration', async () => {
  localStorage.setItem('gmweb.scope:1:alice', JSON.stringify({ gameId: 1, environmentId: 10 }));
  const view = render(
    <ScopeProvider>
      <Selection />
    </ScopeProvider>,
  );
  await screen.findByText('1:10');
  auth.user = { username: 'alice', tenantId: 1, role: 'VIEWER', permissions: ['workflow:read'] };
  view.rerender(
    <ScopeProvider>
      <Selection />
    </ScopeProvider>,
  );
  await screen.findByText('0 games');
  expect(getScopeSelection()).toEqual({});
  expect(listGames).toHaveBeenCalledTimes(1);
  auth.user = { ...auth.user, permissions: ['workflow:read', 'config:read'] };
  view.rerender(
    <ScopeProvider>
      <Selection />
    </ScopeProvider>,
  );
  await screen.findByText('1:10');
  expect(listGames).toHaveBeenCalledTimes(2);
});

it('keeps a real catalog failure closed for an account with configuration read', async () => {
  vi.mocked(listGames).mockRejectedValueOnce(new Error('Catalog rejected'));
  render(
    <ScopeProvider>
      <Selection />
    </ScopeProvider>,
  );
  await screen.findByText('游戏与环境加载失败');
  expect(screen.queryByText('2 games')).toBeNull();
  expect(getScopeSelection()).toEqual({});
});
