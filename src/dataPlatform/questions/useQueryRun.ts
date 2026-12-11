import { useLayoutEffect, useRef, useState } from 'react';
import type { ApiError } from '../../apiClient';
import type { ReadResult, QueryPage } from '../types';
import type { PlanReview } from './types';
import { closeQuerySession, nextQueryPage } from './api';

type Outcome = { result?: ReadResult; review?: PlanReview; page?: QueryPage };
type RunParameters = Record<string, unknown>;
type RunOptions = { parameters?: RunParameters; keepPage?: boolean };
function dispose(cursor?: string) {
  if (cursor) void closeQuerySession(cursor).catch(() => {});
}

function canRetryPage(error: unknown) {
  const { status, code } = (error as ApiError | null) ?? {};
  return (
    status === undefined ||
    (status === 409 && code === 'QUERY_CURSOR_BUSY') ||
    status === 408 ||
    status === 429 ||
    (status >= 500 && !code)
  );
}

export function useQueryRun(fingerprint: string) {
  const generation = useRef(0);
  const activeCursor = useRef<string | undefined>(undefined);
  const activeRequest = useRef<AbortController | undefined>(undefined);
  const [busy, setBusy] = useState(false);
  const [exportDependsOnRun, setExportDependsOnRun] = useState(false);
  const [outcome, setOutcome] = useState<
    Outcome & { key: string; parameters?: RunParameters; error?: string; status?: 'cancelled' | 'changed' }
  >();
  const current = outcome?.key === fingerprint ? outcome : undefined;
  // Reset the execution state before the committed controls can start a new run.
  useLayoutEffect(() => {
    ++generation.current;
    setBusy(false);
    setOutcome((previous) =>
      previous?.result || previous?.page ? { key: fingerprint, status: 'changed' } : undefined,
    );
    return () => {
      ++generation.current;
      activeRequest.current?.abort();
      activeRequest.current = undefined;
      dispose(activeCursor.current);
      activeCursor.current = undefined;
    };
  }, [fingerprint]);
  const run = async (
    load: (signal: AbortSignal) => Promise<Outcome>,
    { parameters, keepPage = false }: RunOptions = {},
  ) => {
    const request = ++generation.current;
    activeRequest.current?.abort();
    const controller = new AbortController();
    activeRequest.current = controller;
    // Once a parameterized run is requested, losing its result must not silently switch export to saved defaults.
    const usesParameters = !!parameters && Object.keys(parameters).length > 0;
    if (usesParameters) setExportDependsOnRun(true);
    if (!keepPage) {
      dispose(activeCursor.current);
      activeCursor.current = undefined;
    }
    setBusy(true);
    if (!keepPage) setOutcome(undefined);
    try {
      const value = await load(controller.signal);
      if (generation.current === request) {
        activeCursor.current = value.page?.cursor;
        if (value.page || value.result) setExportDependsOnRun(usesParameters);
        setOutcome({ key: fingerprint, ...value, parameters });
      } else dispose(value.page?.cursor);
    } catch (error) {
      if (generation.current === request) {
        const retainPage = keepPage && canRetryPage(error);
        if (keepPage && !retainPage) {
          dispose(activeCursor.current);
          activeCursor.current = undefined;
        }
        setOutcome((previous) => ({
          ...(retainPage ? previous : {}),
          key: fingerprint,
          error: error instanceof Error ? error.message : '查询失败',
        }));
      }
    } finally {
      if (generation.current === request) {
        activeRequest.current = undefined;
        setBusy(false);
      }
    }
  };
  const next = () => {
    if (!current?.page) return;
    const { page, parameters } = current;
    return run(async () => ({ page: await nextQueryPage(page) }), { parameters, keepPage: true });
  };
  const close = () => {
    ++generation.current;
    activeRequest.current?.abort();
    activeRequest.current = undefined;
    dispose(activeCursor.current);
    activeCursor.current = undefined;
    setBusy(false);
    setOutcome(busy ? { key: fingerprint, status: 'cancelled' } : undefined);
  };
  const exportRequiresRun = exportDependsOnRun && !current?.page && !current?.result;
  return { current, busy, run, next, close, exportRequiresRun };
}
