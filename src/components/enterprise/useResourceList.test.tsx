import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { apiClient } from '../../apiClient';
import { useResourceList } from './useResourceList';

const notice = vi.hoisted(() => ({ error: vi.fn(), success: vi.fn() }));
vi.mock('../../notifications', () => ({ useNotice: () => notice }));
vi.mock('../../apiClient', () => ({ apiClient: vi.fn() }));
const client = vi.mocked(apiClient);
const deferred = <T,>() => {
  let resolve!: (value: T) => void;
  let reject!: (reason: unknown) => void;
  const promise = new Promise<T>((ok, fail) => {
    resolve = ok;
    reject = fail;
  });
  return { promise, resolve, reject };
};
afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

it('keeps the latest resource and loading state when older requests finish first', async () => {
  const first = deferred<{ data: string[] }>();
  const second = deferred<{ data: string[] }>();
  client.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);
  const { result, rerender } = renderHook(({ path }) => useResourceList<string>(path), {
    initialProps: { path: '/first' },
  });
  rerender({ path: '/second' });
  await act(async () => first.resolve({ data: ['stale'] }));
  expect(result.current.items).toEqual([]);
  expect(result.current.busy).toBe(true);
  await act(async () => second.resolve({ data: ['current'] }));
  expect(result.current.items).toEqual(['current']);
  expect(result.current.busy).toBe(false);
});

it('discards a late older reload and suppresses errors after unmount', async () => {
  const first = deferred<{ data: string[] }>();
  const second = deferred<{ data: string[] }>();
  client.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);
  const { result, unmount } = renderHook(() => useResourceList<string>('/items'));
  let reload!: Promise<void>;
  act(() => {
    reload = result.current.reload();
  });
  await act(async () => {
    second.resolve({ data: ['new'] });
    await reload;
  });
  expect(result.current.items).toEqual(['new']);
  unmount();
  await act(async () => first.reject(new Error('stale')));
  expect(notice.error).not.toHaveBeenCalled();
});

it('does not reload the old path after an action completes on a different resource', async () => {
  client.mockResolvedValue({ data: [] });
  const mutation = deferred<void>();
  const { result, rerender } = renderHook(({ path }) => useResourceList<string>(path), {
    initialProps: { path: '/first' },
  });
  let pending!: Promise<boolean>;
  act(() => {
    pending = result.current.act(() => mutation.promise, 'saved');
  });
  rerender({ path: '/second' });
  await act(async () => {
    mutation.resolve();
    await pending;
  });
  expect(client).toHaveBeenCalledTimes(2);
  expect(notice.success).not.toHaveBeenCalled();
  expect(result.current.busy).toBe(false);
});
