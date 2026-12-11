import { getScopeSelection, setScopeSelection } from './scopeStore';

export type ApiError = Error & {
  status?: number;
  traceId?: string;
  code?: string;
  retryable?: boolean;
  fields?: Record<string, string>;
};
export type ApiRequestOptions = RequestInit & { responseType?: 'json' | 'text' | 'blob' };
type AuthResponse = { token?: string; accessToken?: string; data?: { token?: string; accessToken?: string } };
let accessToken: string | null = null;
let sessionVersion = 0;
let loggingOut = false;
let refreshPromise: Promise<boolean> | null = null;
export const getAccessToken = () => accessToken;
export const setAccessToken = (token: string | null) => {
  accessToken = token;
  sessionVersion += 1;
};
export const clearAccessToken = () => {
  setAccessToken(null);
  setScopeSelection({});
};

export function apiUrl(path: string): string {
  const base = (import.meta.env.VITE_API_BASE_URL || '/api').replace(/\/$/, '');
  return path === '/api' || path.startsWith('/api/') ? base + path.slice(4) : path;
}

/** Refreshes the cookie session once for concurrent callers. */
export function refreshSession(): Promise<boolean> {
  if (loggingOut) return Promise.resolve(false);
  if (!refreshPromise) {
    const version = sessionVersion;
    refreshPromise = fetch(apiUrl('/api/auth/refresh'), {
      method: 'POST',
      credentials: 'include',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json' },
    })
      .then(async (response) => {
        if (!response.ok) return false;
        const value = response.status === 204 ? null : ((await response.json()) as AuthResponse);
        const token = value?.token || value?.accessToken || value?.data?.token || value?.data?.accessToken;
        if (!token || version !== sessionVersion) return false;
        setAccessToken(token);
        return true;
      })
      .catch(() => false)
      .finally(() => {
        refreshPromise = null;
      });
  }
  return refreshPromise;
}

function redirectToLogin() {
  if (globalThis.location.pathname !== '/login') globalThis.location.assign('/login');
}

async function request<T>(path: string, options: ApiRequestOptions, retried: boolean): Promise<T> {
  const traceId = globalThis.crypto?.randomUUID?.() ?? `${Date.now()}-${Math.random()}`;
  const tokenAtStart = accessToken;
  const version = sessionVersion;
  const { responseType = 'json', ...fetchOptions } = options;
  const headers = new Headers(options.headers);
  if (!headers.has('Accept')) headers.set('Accept', responseType === 'text' ? 'text/csv' : 'application/json');
  if (!headers.has('Content-Type') && !(options.body instanceof FormData))
    headers.set('Content-Type', 'application/json');
  if (accessToken) headers.set('Authorization', `Bearer ${accessToken}`);
  headers.set('X-Trace-Id', traceId);
  const unscoped =
    path.startsWith('/api/auth/') ||
    /^\/api\/data-platform\/read\/workspace-games(\?|$)/.test(path) ||
    /^\/api\/admin\/platform\/(games|environments)(\?|$)/.test(path);
  const scope = unscoped ? {} : getScopeSelection();
  if (scope.gameId != null) headers.set('X-Game', String(scope.gameId));
  else headers.delete('X-Game');
  if (scope.environmentId != null) headers.set('X-Environment', String(scope.environmentId));
  else headers.delete('X-Environment');
  const response = await fetch(apiUrl(path), {
    ...fetchOptions,
    credentials: options.credentials || 'include',
    headers,
  });
  const authEndpoint = path.startsWith('/api/auth/') && path !== '/api/auth/me';
  if (response.status === 401 && !authEndpoint) {
    if (!retried && !loggingOut) {
      if (accessToken && accessToken !== tokenAtStart) return request(path, options, true);
      if (version === sessionVersion && (await refreshSession())) return request(path, options, true);
    }
    if (accessToken === tokenAtStart) clearAccessToken();
    redirectToLogin();
  }
  if (!response.ok) {
    let message = response.status === 403 ? '权限不足' : `请求失败 (${response.status})`;
    try {
      const body = await response.json();
      if (typeof body?.message === 'string' && body.message) message = body.message;
      const error = new Error(message) as ApiError;
      error.code = body?.error?.code;
      error.retryable = body?.error?.retryable;
      error.fields = body?.error?.fields;
      error.status = response.status;
      error.traceId = response.headers.get('X-Trace-Id') || traceId;
      throw error;
    } catch (parseError) {
      if (parseError instanceof Error && 'status' in parseError) throw parseError;
      /* Some proxy and security responses have no JSON body. */
    }
    const error = new Error(message) as ApiError;
    error.status = response.status;
    error.traceId = response.headers.get('X-Trace-Id') || traceId;
    throw error;
  }
  if (response.status === 204) return null as T;
  if (responseType === 'blob') return response.blob() as Promise<T>;
  const contentType = response.headers.get('content-type') || '';
  return (
    responseType === 'text' || contentType.includes('text/csv') || contentType.includes('text/plain')
      ? response.text()
      : response.json()
  ) as Promise<T>;
}

export function apiClient<T>(path: string, options: ApiRequestOptions = {}): Promise<T> {
  return request<T>(path, options, false);
}

export async function logout(): Promise<void> {
  loggingOut = true;
  clearAccessToken();
  try {
    // Wait for a pending rotation before revoking the cookie it may have replaced.
    await refreshPromise;
    const response = await fetch(apiUrl('/api/auth/logout'), {
      method: 'POST',
      credentials: 'include',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json' },
    });
    if (!response.ok) throw new Error('退出登录失败');
  } finally {
    clearAccessToken();
    loggingOut = false;
  }
}
