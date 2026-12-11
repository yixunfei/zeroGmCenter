import { useCallback, useRef, useState, type FormEvent } from 'react';
import { Link } from 'react-router-dom';
import { hasPermission, useAuth } from '../auth';
import { useScope } from '../scope';
import type { ApiError } from '../apiClient';
import { InputField, StatusMessage } from '../dataPlatform/components/Primitives';
import {
  readReviewOptions,
  readTicketWorkflows,
  startTicketReview,
  ticketRequestKey,
  type TicketReview,
  type TicketSummary,
} from './supportApi';
import { useSupportRead } from './useSupportRead';

const states: Record<string, string> = {
  PENDING: '待审批',
  SUCCEEDED: '已通过',
  REJECTED: '已拒绝',
  EXPIRED: '已到期',
};

export function SupportTicketWorkflows({
  id,
  ticket,
  refresh,
}: {
  id: string;
  ticket?: TicketSummary;
  refresh: () => void;
}) {
  const { user } = useAuth();
  const scope = useScope();
  const [cursors, setCursors] = useState(['0']);
  const after = cursors[cursors.length - 1];
  const history = useSupportRead(useCallback((signal) => readTicketWorkflows(id, after, signal), [id, after]));
  const [open, setOpen] = useState(false);
  const writable =
    user && ['support:write', 'workflow:read', 'workflow:execute'].every((key) => hasPermission(user, key));
  const reload = () => {
    history.refresh();
    refresh();
  };
  return (
    <section className="panel support-workflows">
      <div className="toolbar">
        <h2>人工流程</h2>
        <button className="outline" disabled={history.busy} onClick={reload}>
          刷新流程
        </button>
        {writable && (
          <button className="outline" onClick={() => setOpen((value) => !value)}>
            {open ? '收起流程申请' : '发起人工流程'}
          </button>
        )}
      </div>
      <p className="muted">审批在工作流管理中完成。流程结果保留在这里，工单处理状态由客服明确更新。</p>
      <StatusMessage busy={history.busy} error={history.error} retry={history.refresh} />
      {history.value?.items.map((link) => (
        <article className="support-entry" key={link.id}>
          <p>
            {link.requestedBy} · {new Date(link.createdAt).toLocaleString()}
          </p>
          <p className="support-prose">{link.reason}</p>
          {link.available && link.workflow ? (
            <p>
              实例 {link.workflow.id} · {link.workflow.key} v{link.workflow.version} ·{' '}
              {states[link.workflow.status] ?? '状态待核对'}{' '}
              <Link to="/workflows" onClick={() => scope.setGameId(undefined)}>
                在租户范围查看流程
              </Link>
            </p>
          ) : (
            <p className="muted">关联流程当前不可查看</p>
          )}
        </article>
      ))}
      {history.value?.items.length === 0 && <p className="muted">尚未发起人工流程</p>}
      <div className="pager">
        <button
          disabled={history.busy || cursors.length === 1}
          onClick={() => setCursors((value) => value.slice(0, -1))}
        >
          较新流程
        </button>
        <button
          disabled={history.busy || !history.value?.nextAfter}
          onClick={() => setCursors((value) => [...value, history.value!.nextAfter!])}
        >
          较早流程
        </button>
      </div>
      {writable && open && (
        <ReviewForm
          id={id}
          ticket={ticket}
          refresh={() => {
            setCursors(['0']);
            reload();
          }}
        />
      )}
    </section>
  );
}

function ReviewForm({ id, ticket, refresh }: { id: string; ticket?: TicketSummary; refresh: () => void }) {
  const options = useSupportRead(useCallback((signal) => readReviewOptions(id, signal), [id]));
  const [selected, setSelected] = useState('');
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const inFlight = useRef(false);
  const pending = useRef<{ signature: string; key: string; form: TicketReview } | null>(null);
  async function submit(event: FormEvent) {
    event.preventDefault();
    const option = options.value?.find((value) => `${value.key}:${value.version}` === selected);
    if (!ticket || !option || inFlight.current || !reason.trim()) return;
    const signature = JSON.stringify({ selected, reason: reason.trim() });
    if (pending.current?.signature !== signature)
      pending.current = {
        signature,
        key: ticketRequestKey(),
        form: {
          expectedVersion: ticket.version,
          definitionKey: option.key,
          definitionVersion: String(option.version),
          reason: reason.trim(),
        },
      };
    inFlight.current = true;
    setBusy(true);
    setError('');
    try {
      await startTicketReview(id, pending.current.form, pending.current.key);
      pending.current = null;
      setReason('');
      refresh();
      options.refresh();
    } catch (failure) {
      const error = failure as ApiError;
      setError(error.message || '人工流程申请失败');
      if (error.status === 409) {
        pending.current = null;
        refresh();
        options.refresh();
      }
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }
  return (
    <form className="support-form" onSubmit={submit}>
      <h3>申请独立人工审批</h3>
      <StatusMessage busy={options.busy} error={options.error} retry={options.refresh} />
      <InputField label="人工流程版本">
        <select
          required
          value={selected}
          disabled={busy || options.busy}
          onChange={(event) => setSelected(event.target.value)}
        >
          <option value="">请选择已发布版本</option>
          {options.value?.map((option) => (
            <option key={`${option.key}:${option.version}`} value={`${option.key}:${option.version}`}>
              {option.key} v{option.version}
            </option>
          ))}
        </select>
      </InputField>
      {options.value?.length === 0 && (
        <p className="muted">当前工单没有可用人工流程，请由有权管理流程的人发布合适版本。</p>
      )}
      <InputField label="流程申请原因">
        <textarea
          required
          maxLength={2000}
          rows={3}
          value={reason}
          disabled={busy}
          onChange={(event) => setReason(event.target.value)}
        />
      </InputField>
      <p className="muted">
        已结束流程可重新申请；已有未结束流程或工单已解决时需先按当前状态处理。本申请只进行人工审批。
      </p>
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      <button
        className="primary"
        disabled={busy || !ticket || ticket.status === 'RESOLVED' || options.busy || !selected}
      >
        {busy ? '正在申请…' : '确认发起人工流程'}
      </button>
    </form>
  );
}
