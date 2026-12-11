import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { apiClient } from '../../apiClient';
import { useCsvImport } from './useCsvImport';
import { useBatchDraft } from './useBatchDraft';
import { useBatchStatistics } from './BatchStatistics';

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
const fileWith = (name: string, text: Promise<string>) => {
  const file = new File([], name, { type: 'text/csv' });
  Object.defineProperty(file, 'text', { value: () => text });
  return file;
};
afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

it('invalidates preview at selection time and ignores out-of-order CSV reads', async () => {
  const old = deferred<string>();
  const latest = deferred<string>();
  const invalidate = vi.fn();
  const { result } = renderHook(() => useCsvImport(invalidate));
  let first!: Promise<void>;
  let second!: Promise<void>;
  act(() => {
    first = result.current.select(fileWith('old.csv', old.promise));
  });
  act(() => {
    second = result.current.select(fileWith('new.csv', latest.promise));
  });
  expect(invalidate).toHaveBeenCalledTimes(2);
  expect(result.current.content).toBe('');
  await act(async () => {
    latest.resolve('NEW');
    await second;
  });
  await act(async () => {
    old.resolve('OLD');
    await first;
  });
  expect(result.current.filename).toBe('new.csv');
  expect(result.current.content).toBe('NEW');
  expect(result.current.reading).toBe(false);
});

it('a stale CSV failure cannot clear a newer successful selection', async () => {
  const old = deferred<string>();
  const { result } = renderHook(() => useCsvImport(vi.fn()));
  let first!: Promise<void>;
  act(() => {
    first = result.current.select(fileWith('old.csv', old.promise));
  });
  await act(async () => result.current.select(fileWith('new.csv', Promise.resolve('NEW'))));
  await act(async () => {
    old.reject(new Error('read failed'));
    await first;
  });
  expect(result.current.content).toBe('NEW');
  expect(notice.error).not.toHaveBeenCalled();
});

it('keeps statistics bound to the latest selected batch', async () => {
  const first = deferred<{ data: { quantity: number; usedCount: number; available: number } }>();
  client
    .mockReturnValueOnce(first.promise)
    .mockResolvedValueOnce({ data: { quantity: 22, usedCount: 0, available: 22 } });
  const { result } = renderHook(() => useBatchStatistics());
  const batch = { id: 1, name: 'old', codeType: 'RANDOM', quantity: 1, status: 'ENABLED' };
  let old!: Promise<void>;
  act(() => {
    old = result.current.inspect(batch);
  });
  await act(async () => result.current.inspect({ ...batch, id: 2, name: 'new' }));
  await act(async () => {
    first.resolve({ data: { quantity: 1, usedCount: 0, available: 1 } });
    await old;
  });
  expect(result.current.selected?.name).toBe('new');
  expect(result.current.stats?.quantity).toBe(22);
});

it('reuses the idempotency key after an uncertain submit and prevents double submission', async () => {
  const submission = deferred<unknown>();
  client
    .mockResolvedValueOnce({ data: { valid: true } })
    .mockReturnValueOnce(submission.promise)
    .mockResolvedValueOnce({ data: {} });
  const reload = vi.fn().mockResolvedValue(undefined);
  const { result } = renderHook(() => useBatchDraft(reload));
  act(() => {
    result.current.set('batchName', 'batch');
    result.current.set('reward', 'coins');
  });
  await act(async () => result.current.doPreview());
  let first!: Promise<void>;
  act(() => {
    first = result.current.create();
    void result.current.create();
  });
  expect(client).toHaveBeenCalledTimes(2);
  await act(async () => {
    submission.reject(new Error('lost response'));
    await first;
  });
  await act(async () => result.current.create());
  const firstKey = client.mock.calls[1][1]?.headers;
  expect(client.mock.calls[2][1]?.headers).toEqual(firstKey);
  expect(reload).toHaveBeenCalledOnce();
});
