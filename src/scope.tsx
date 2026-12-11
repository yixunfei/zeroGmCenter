import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import {
  listEnvironments,
  listGames,
  listQueryWorkspaceGames,
  type PlatformEnvironment,
  type WorkspaceGame,
} from './platformApi';
import { hasPermission, useAuth } from './auth';
import { setScopeSelection, type ScopeSelection } from './scopeStore';

export type { ScopeSelection };
type ScopeContextValue = ScopeSelection & {
  games: WorkspaceGame[];
  environments: PlatformEnvironment[];
  setGameId: (id?: number) => void;
  setEnvironmentId: (id?: number) => void;
  loading: boolean;
  refresh: () => Promise<void>;
};
const ScopeContext = createContext<ScopeContextValue | null>(null);
type Directory = 'platform' | 'queries' | 'none';

function readSelection(key: string): ScopeSelection {
  try {
    const value = JSON.parse(localStorage.getItem(key) || '{}');
    return {
      gameId: Number.isSafeInteger(value.gameId) && value.gameId > 0 ? value.gameId : undefined,
      environmentId:
        Number.isSafeInteger(value.environmentId) && value.environmentId > 0 ? value.environmentId : undefined,
    };
  } catch {
    return {};
  }
}

export function ScopeProvider({ children }: { children: ReactNode }) {
  const { user, loading } = useAuth();
  const identity = !loading && user ? `${user.tenantId ?? 'default'}:${user.username}` : '';
  let directory: Directory = 'none';
  if (!loading && user) {
    if (hasPermission(user, 'config:read')) directory = 'platform';
    else if (hasPermission(user, 'query:read')) directory = 'queries';
  }
  return (
    <UserScope key={`${identity}:${directory}`} identity={identity} directory={directory}>
      {children}
    </UserScope>
  );
}

async function loadDirectory(directory: Directory): Promise<[WorkspaceGame[], PlatformEnvironment[]]> {
  if (directory === 'queries') return [await listQueryWorkspaceGames(), []];
  if (directory === 'platform') return Promise.all([listGames(), listEnvironments()]);
  return [[], []];
}

function UserScope({ identity, directory, children }: { identity: string; directory: Directory; children: ReactNode }) {
  const storageKey = `gmweb.scope:${identity}`;
  const [games, setGames] = useState<WorkspaceGame[]>([]);
  const [environments, setEnvironments] = useState<PlatformEnvironment[]>([]);
  const [selection, setSelection] = useState<ScopeSelection>({});
  const [loading, setLoading] = useState(Boolean(identity));
  const [error, setError] = useState(false);
  const [retry, setRetry] = useState(0);
  useEffect(() => {
    let active = true;
    setScopeSelection({});
    if (!identity) return;
    setLoading(true);
    setError(false);
    if (directory === 'none') {
      setGames([]);
      setEnvironments([]);
      setSelection({});
      setLoading(false);
      return;
    }
    loadDirectory(directory)
      .then(([games, environments]) => {
        if (!active) return;
        const stored = readSelection(storageKey);
        const gameId = games.some((game) => game.id === stored.gameId) ? stored.gameId : undefined;
        const environmentId = environments.some(
          (environment) => environment.id === stored.environmentId && gameId != null && environment.gameId === gameId,
        )
          ? stored.environmentId
          : undefined;
        const restored = { gameId, environmentId };
        setGames(games);
        setEnvironments(environments);
        setSelection(restored);
        setScopeSelection(restored);
      })
      .catch(() => {
        if (active) setError(true);
      })
      .finally(() => {
        if (active) setLoading(false);
      });
    return () => {
      active = false;
      setScopeSelection({});
    };
  }, [identity, storageKey, retry, directory]);
  const refresh = useCallback(async () => {
    if (directory === 'none') return;
    const [nextGames, nextEnvironments] = await loadDirectory(directory);
    setGames(nextGames);
    setEnvironments(nextEnvironments);
  }, [directory]);
  const value = useScopeActions(games, environments, loading, selection, storageKey, setSelection, refresh);
  return (
    <ScopeContext.Provider value={value}>
      {loading ? (
        <p className="muted">正在加载游戏与环境…</p>
      ) : error ? (
        <div className="panel">
          <p className="error">游戏与环境加载失败</p>
          <button onClick={() => setRetry((value) => value + 1)}>重试</button>
        </div>
      ) : (
        children
      )}
    </ScopeContext.Provider>
  );
}

function useScopeActions(
  games: WorkspaceGame[],
  environments: PlatformEnvironment[],
  loading: boolean,
  selection: ScopeSelection,
  storageKey: string,
  setSelection: (selection: ScopeSelection) => void,
  refresh: () => Promise<void>,
) {
  return useMemo<ScopeContextValue>(() => {
    const update = (next: ScopeSelection) => {
      setScopeSelection(next);
      setSelection(next);
      try {
        localStorage.setItem(storageKey, JSON.stringify(next));
      } catch {
        /* Storage may be disabled. */
      }
    };
    return {
      ...selection,
      games,
      loading,
      refresh,
      environments: environments.filter(
        (environment) => selection.gameId == null || environment.gameId === selection.gameId,
      ),
      setGameId: (gameId) => update({ gameId: games.some((game) => game.id === gameId) ? gameId : undefined }),
      setEnvironmentId: (environmentId) =>
        update({
          ...selection,
          environmentId: environments.some(
            (environment) =>
              environment.id === environmentId && selection.gameId != null && environment.gameId === selection.gameId,
          )
            ? environmentId
            : undefined,
        }),
    };
  }, [games, environments, loading, selection, storageKey, refresh]);
}

export function useScope() {
  const value = useContext(ScopeContext);
  if (!value) throw new Error('useScope must be used within ScopeProvider');
  return value;
}
