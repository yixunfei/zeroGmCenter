import { useEffect, useRef, useState } from 'react';
import { getPageRelease, submitPageRelease, type PageDefinition } from '../adminApi';
import type { ApiError } from '../apiClient';
import { useNotice } from '../notifications';

const terminal = new Set(['FAILED', 'DEAD_LETTER', 'MANUAL_REVIEW', 'COMPENSATED']);
type Attempt = { page: PageDefinition; key: string; revision?: number; commandId?: number };

export function usePageRelease(onFinished: () => void) {
  const notice = useNotice();
  const active = useRef<AbortController | null>(null);
  const [attempt, setAttempt] = useState<Attempt>();
  const [running, setRunning] = useState(false);
  const [message, setMessage] = useState('');
  useEffect(() => () => active.current?.abort(), []);

  async function monitor(request: Attempt) {
    if (active.current) return;
    const controller = new AbortController();
    active.current = controller;
    setAttempt(request);
    setRunning(true);
    setMessage('');
    let current = request;
    const releaseName = request.revision === undefined ? '发布' : '回滚';
    try {
      const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(20000)]);
      const command =
        current.commandId === undefined
          ? await submitPageRelease(current.page, current.key, current.revision, signal)
          : await getPageRelease(current.page.id, current.commandId, signal);
      if (controller.signal.aborted) return;
      current = { ...current, commandId: command.id };
      setAttempt(current);
      let status = command;
      while (!signal.aborted && status.status !== 'SUCCEEDED' && !terminal.has(status.status)) {
        await new Promise<void>((resolve) => setTimeout(resolve, 400));
        status = await getPageRelease(current.page.id, status.id, signal);
      }
      signal.throwIfAborted();
      setAttempt(undefined);
      if (status.status === 'SUCCEEDED') setMessage(`页面已${releaseName}`);
      else notice.error(new Error(status.lastError || `命令 #${status.id} ${status.status}`), `页面${releaseName}失败`);
      onFinished();
    } catch (error) {
      if (controller.signal.aborted) return;
      const status = (error as ApiError).status;
      if (current.commandId === undefined && status && status >= 400 && status < 500) {
        setAttempt(undefined);
        notice.error(error, `页面${releaseName}请求失败`);
        onFinished();
      } else {
        notice.error(new Error('暂时无法确认结果，可以继续查询发布状态'));
      }
    } finally {
      active.current = null;
      if (!controller.signal.aborted) setRunning(false);
    }
  }

  return {
    attempt,
    running,
    message,
    start: (page: PageDefinition, revision?: number) => void monitor({ page, revision, key: crypto.randomUUID() }),
    resume: () => {
      if (attempt) void monitor(attempt);
    },
  };
}
