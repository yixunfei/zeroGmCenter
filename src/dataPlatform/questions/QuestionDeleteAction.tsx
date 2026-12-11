import { useId, useLayoutEffect, useRef, useState } from 'react';
import { Trash2 } from 'lucide-react';

export function QuestionDeleteAction({ name, busy, onDelete }: { name: string; busy: boolean; onDelete: () => void }) {
  const [confirming, setConfirming] = useState(false);
  const warningId = useId();
  const trigger = useRef<HTMLButtonElement>(null);
  const keep = useRef<HTMLButtonElement>(null);
  const restoreTrigger = useRef(false);
  useLayoutEffect(() => {
    if (confirming) {
      keep.current?.focus();
    } else if (restoreTrigger.current) {
      restoreTrigger.current = false;
      trigger.current?.focus();
    }
  }, [confirming]);

  const cancel = () => {
    if (busy) return;
    restoreTrigger.current = true;
    setConfirming(false);
  };
  if (!confirming)
    return (
      <button type="button" ref={trigger} disabled={busy} onClick={() => setConfirming(true)}>
        <Trash2 size={16} />
        删除查询
      </button>
    );
  return (
    <div
      className="dq-delete-confirm"
      role="group"
      aria-labelledby={warningId}
      onKeyDown={(event) => {
        if (event.key !== 'Escape') return;
        event.preventDefault();
        event.stopPropagation();
        cancel();
      }}
    >
      <p id={warningId}>删除「{name}」及其收藏记录？此操作无法撤销，业务数据保持原样。</p>
      <button type="button" ref={keep} aria-disabled={busy || undefined} onClick={cancel}>
        保留查询
      </button>
      <button
        type="button"
        aria-disabled={busy || undefined}
        className="danger"
        onClick={() => {
          if (!busy) onDelete();
        }}
      >
        {busy ? '正在删除…' : '确认删除查询'}
      </button>
    </div>
  );
}
