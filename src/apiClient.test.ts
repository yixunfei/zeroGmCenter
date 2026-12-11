import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest';
import { apiClient, clearAccessToken, getAccessToken, logout, setAccessToken, refreshSession } from './apiClient';

describe('apiClient session lifecycle', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.unstubAllEnvs();
  });
  beforeEach(() => {
    clearAccessToken();
    vi.restoreAllMocks();
    history.replaceState({}, '', '/dashboard');
  });
  it('adds JWT, trace header, and includes cookies', async () => {
    setAccessToken('jwt');
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('{"ok":true}', { status: 200 }));
    await apiClient('/health');
    const init = fetchMock.mock.calls[0][1] as RequestInit;
    expect(new Headers(init.headers).get('Authorization')).toBe('Bearer jwt');
    expect(new Headers(init.headers).get('X-Trace-Id')).toBeTruthy();
    expect(init.credentials).toBe('include');
  });
  it('refreshes once and replays the original request', async () => {
    setAccessToken('expired');
    const fetchMock = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(new Response('{}', { status: 401 }))
      .mockResolvedValueOnce(new Response('{"token":"fresh"}', { status: 200 }))
      .mockResolvedValueOnce(new Response('{}', { status: 200 }));
    await apiClient('/private');
    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(fetchMock.mock.calls[1][0]).toBe('/api/auth/refresh');
    expect(getAccessToken()).toBe('fresh');
  });
  it('shares one refresh request for concurrent 401s', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch');
    fetchMock
      .mockResolvedValueOnce(new Response('{}', { status: 401 }))
      .mockResolvedValueOnce(new Response('{}', { status: 401 }))
      .mockResolvedValueOnce(new Response('{"token":"fresh"}', { status: 200 }))
      .mockImplementation(async () => new Response('{}', { status: 200 }));
    await Promise.all([apiClient('/a'), apiClient('/b')]);
    expect(fetchMock.mock.calls.filter(([path]) => path === '/api/auth/refresh')).toHaveLength(1);
  });
  it('clears token and redirects when refresh fails', async () => {
    setAccessToken('expired');
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('{}', { status: 401 }));
    const assign = vi.fn();
    vi.stubGlobal('location', { pathname: '/dashboard', assign });
    await expect(apiClient('/private')).rejects.toMatchObject({ status: 401 });
    expect(getAccessToken()).toBeNull();
    expect(assign).toHaveBeenCalledWith('/login');
  });
  it('exposes status and trace id on non-auth errors', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('{}', { status: 400 }));
    await expect(apiClient('/private')).rejects.toMatchObject({ status: 400, traceId: expect.any(String) });
  });
  it('uses a permission error for 403', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('{}', { status: 403 }));
    await expect(apiClient('/admin')).rejects.toThrow('权限不足');
  });
  it('calls backend logout and clears memory token', async () => {
    setAccessToken('jwt');
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response(null, { status: 204 }));
    await logout();
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/auth/logout',
      expect.objectContaining({ method: 'POST', credentials: 'include' }),
    );
    expect(getAccessToken()).toBeNull();
  });
  it('honors the configured API base for requests and refresh', async () => {
    vi.stubEnv('VITE_API_BASE_URL', 'https://console.example/api/');
    const mocked = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(new Response('{}', { status: 401 }))
      .mockResolvedValueOnce(new Response('{"token":"fresh"}'))
      .mockResolvedValueOnce(new Response('{}'));
    await apiClient('/api/users');
    expect(mocked.mock.calls.map(([url]) => url)).toEqual([
      'https://console.example/api/users',
      'https://console.example/api/auth/refresh',
      'https://console.example/api/users',
    ]);
  });

  it('preserves Headers and reads CSV without JSON parsing', async () => {
    const mocked = vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('code,reward\r\nabc,"1,2"'));
    expect(
      await apiClient('/api/export', {
        responseType: 'text',
        headers: new Headers({ 'Idempotency-Key': 'operation-key' }),
      }),
    ).toBe('code,reward\r\nabc,"1,2"');
    expect(new Headers(mocked.mock.calls[0][1]?.headers).get('Idempotency-Key')).toBe('operation-key');
  });

  it('rejects successful refresh responses that contain no token', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('{}'));
    expect(await refreshSession()).toBe(false);
  });

  it('does not restore a token after logout races with refresh', async () => {
    let finish!: (response: Response) => void;
    vi.spyOn(globalThis, 'fetch')
      .mockReturnValueOnce(
        new Promise<Response>((resolve) => {
          finish = resolve;
        }),
      )
      .mockResolvedValueOnce(new Response(null, { status: 204 }));
    const refreshing = refreshSession();
    const loggingOut = logout();
    finish(new Response('{"token":"stale"}'));
    expect(await refreshing).toBe(false);
    await loggingOut;
    expect(getAccessToken()).toBeNull();
  });

  it('clears the session if a refreshed request is still unauthorized', async () => {
    setAccessToken('expired');
    const assign = vi.fn();
    vi.stubGlobal('location', { pathname: '/dashboard', assign });
    const mocked = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(new Response('{}', { status: 401 }))
      .mockResolvedValueOnce(new Response('{"token":"fresh"}'))
      .mockResolvedValueOnce(new Response('{}', { status: 401 }));
    await expect(apiClient('/private')).rejects.toMatchObject({ status: 401 });
    expect(mocked).toHaveBeenCalledTimes(3);
    expect(getAccessToken()).toBeNull();
    expect(assign).toHaveBeenCalledWith('/login');
  });

  it('shows the backend validation message', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('{"message":"title is required"}', { status: 400 }));
    await expect(apiClient('/api/draft')).rejects.toThrow('title is required');
  });
});
