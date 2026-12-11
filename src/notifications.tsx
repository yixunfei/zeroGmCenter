import { createContext, useContext, useCallback, useMemo, useState, type ReactNode } from 'react';
import type { ApiError } from './apiClient';

type Notice = { id: number; kind: 'success' | 'error' | 'info'; message: string; traceId?: string };
type NoticeContextValue = {
  notices: Notice[];
  success: (message: string) => void;
  error: (error: unknown, fallback?: string) => void;
  info: (message: string) => void;
  dismiss: (id: number) => void;
};
const NoticeContext = createContext<NoticeContextValue | null>(null);
let nextId = 1;
export function NoticeProvider({ children }: { children: ReactNode }) {
  const [notices, setNotices] = useState<Notice[]>([]);
  const add = useCallback((notice: Omit<Notice, 'id'>) => {
    const id = nextId++;
    setNotices((items) => [...items, { ...notice, id }]);
    window.setTimeout(() => setNotices((items) => items.filter((item) => item.id !== id)), 5000);
  }, []);
  const actions = useMemo(
    () => ({
      success: (message: string) => add({ kind: 'success', message }),
      info: (message: string) => add({ kind: 'info', message }),
      error: (input: unknown, fallback = '操作失败') => {
        const e = input as ApiError;
        add({ kind: 'error', message: e?.message || fallback, traceId: e?.traceId });
      },
      dismiss: (id: number) => setNotices((items) => items.filter((item) => item.id !== id)),
    }),
    [add],
  );
  const value = useMemo(() => ({ ...actions, notices }), [actions, notices]);
  return (
    <NoticeContext.Provider value={value}>
      {children}
      <div className="notice-stack" aria-live="polite">
        {notices.map((notice) => (
          <div className={`notice ${notice.kind}`} key={notice.id}>
            <span>{notice.message}</span>
            {notice.traceId && <small>traceId: {notice.traceId}</small>}
            <button aria-label="关闭通知" onClick={() => value.dismiss(notice.id)}>
              ×
            </button>
          </div>
        ))}
      </div>
    </NoticeContext.Provider>
  );
}
export function useNotice() {
  const value = useContext(NoticeContext);
  if (!value) throw new Error('useNotice must be used within NoticeProvider');
  return value;
}
