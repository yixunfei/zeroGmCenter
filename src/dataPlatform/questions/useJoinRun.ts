import { useEffect, useRef, useState } from 'react';
import { cancelJoin, runJoin, type JoinRequest, type JoinResult } from './joinApi';

export function useJoinRun() {
  const active = useRef<{ id: string; controller: AbortController } | null>(null);
  const [result, setResult] = useState<JoinResult>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [cancelState, setCancelState] = useState<'idle' | 'sending' | 'accepted'>('idle');

  useEffect(
    () => () => {
      const attempt = active.current;
      if (!attempt) return;
      attempt.controller.abort();
      void cancelJoin(attempt.id).catch(() => undefined);
    },
    [],
  );

  function clear() {
    setResult(undefined);
    setError('');
  }

  async function run(request: JoinRequest) {
    if (active.current) return;
    const attempt = { id: crypto.randomUUID(), controller: new AbortController() };
    active.current = attempt;
    clear();
    setBusy(true);
    try {
      const response = await runJoin(attempt.id, request, attempt.controller.signal);
      if (!attempt.controller.signal.aborted) {
        setError('');
        setResult(response);
      }
    } catch (failure) {
      if (!attempt.controller.signal.aborted) setError(failure instanceof Error ? failure.message : '关联查询失败');
    } finally {
      active.current = null;
      if (!attempt.controller.signal.aborted) {
        setBusy(false);
        setCancelState('idle');
      }
    }
  }

  async function cancel() {
    const attempt = active.current;
    if (!attempt) return;
    setCancelState('sending');
    try {
      const accepted = await cancelJoin(attempt.id);
      if (active.current !== attempt || attempt.controller.signal.aborted) return;
      setCancelState(accepted ? 'accepted' : 'idle');
      setError(accepted ? '' : '当前节点没有接到可取消的任务，请稍后重试');
    } catch (failure) {
      if (active.current !== attempt || attempt.controller.signal.aborted) return;
      setCancelState('idle');
      setError(failure instanceof Error ? failure.message : '取消请求失败');
    }
  }

  return { result, error, busy, cancelState, clear, run, cancel };
}
