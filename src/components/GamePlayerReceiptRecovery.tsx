import { useEffect, useRef, useState, useSyncExternalStore } from 'react';
import { Link } from 'react-router-dom';
import { findGamePlayerCommandReceipt, findItemGrantReceipt } from '../playerApi';
import { pendingReceiptSnapshot, receiptKeys, watchReceipts } from './gamePlayerReceiptStorage';

async function findBatch(key: string, signal: AbortSignal) {
  return (await findItemGrantReceipt(key, signal))?.batchId;
}

async function findTask(key: string, signal: AbortSignal) {
  return (await findGamePlayerCommandReceipt(key, signal))?.taskId;
}

const batch = { heading: '发奖受理核对', name: '批次', parameter: 'itemGrantBatch', find: findBatch };
const task = { heading: '角色命令受理核对', name: '任务', parameter: 'task', find: findTask };

export function ItemGrantReceiptRecovery({ scope }: { scope: string }) {
  return <ReceiptRecovery scope={scope} kind={batch} />;
}

export function GamePlayerCommandReceiptRecovery({ scope }: { scope: string }) {
  return <ReceiptRecovery scope={scope} kind={task} />;
}

function ReceiptRecovery({ scope, kind }: { scope: string; kind: typeof batch }) {
  const snapshot = useSyncExternalStore(watchReceipts, () => pendingReceiptSnapshot(scope));
  const pending = receiptKeys(snapshot);
  if (!pending.length) return null;
  return (
    <section className="panel" aria-label={kind.heading}>
      <h3>{kind.heading}</h3>
      <ul>
        {pending.map((key) => (
          <ReceiptCheck key={`${scope}:${key}`} requestKey={key} kind={kind} scope={scope} />
        ))}
      </ul>
    </section>
  );
}

function ReceiptCheck({ requestKey, kind, scope }: { requestKey: string; kind: typeof batch; scope: string }) {
  const [result, setResult] = useState<{ id?: string; missing?: true; error?: string }>();
  const [busy, setBusy] = useState(false);
  const active = useRef<AbortController>(null);
  useEffect(() => () => active.current?.abort(), []);

  async function check() {
    if (active.current) return;
    const controller = new AbortController();
    active.current = controller;
    setBusy(true);
    setResult(undefined);
    try {
      const id = await kind.find(requestKey, controller.signal);
      if (!controller.signal.aborted) setResult(id ? { id } : { missing: true });
    } catch (failure) {
      if (!controller.signal.aborted)
        setResult({ error: failure instanceof Error ? failure.message : '暂时无法核对受理结果' });
    } finally {
      active.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  return (
    <li className="toolbar">
      <span>申请 …{requestKey.slice(-8)}</span>
      {result?.id ? (
        <Link
          to={`/commands?${kind.parameter}=${result.id}`}
          state={{ gamePlayerReceipt: { scope, requestKey, id: result.id } }}
        >
          查看已受理{kind.name} #{result.id}
        </Link>
      ) : (
        <button className="outline" type="button" disabled={busy} onClick={() => void check()}>
          {busy ? '正在核对…' : '核对受理结果'}
        </button>
      )}
      {result?.missing && <span role="status">暂未查到受理记录。请稍后再次核对。</span>}
      {result?.error && <span role="alert">{result.error}</span>}
    </li>
  );
}
