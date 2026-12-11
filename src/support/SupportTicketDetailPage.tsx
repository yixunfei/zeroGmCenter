import { TicketOverview, TicketTimeline } from './SupportTicketViews';
import { SupportTicketWorkflows } from './SupportTicketWorkflows';
import { SupportTicketEvidence } from './SupportTicketEvidence';
import { useCallback, useRef, useState, type FormEvent } from 'react';
import { Link, useParams } from 'react-router-dom';
import { hasPermission, useAuth } from '../auth';
import { useScope } from '../scope';
import type { ApiError } from '../apiClient';
import { InputField, StatusMessage } from '../dataPlatform/components/Primitives';
import {
  changeTicket,
  readEntries,
  readTicket,
  ticketRequestKey,
  ticketStates,
  type TicketChange,
  type TicketState,
} from './supportApi';
import { useSupportRead } from './useSupportRead';

export function SupportTicketDetailPage() {
  const { id = '' } = useParams();
  const { user } = useAuth();
  const scope = useScope();
  return (
    <TicketDetail key={`${id}:${user?.tenantId}:${user?.username}:${scope.gameId}:${scope.environmentId}`} id={id} />
  );
}

function TicketDetail({ id }: { id: string }) {
  const { user } = useAuth();
  const data = useSupportRead(useCallback((signal) => readTicket(id, signal), [id]));
  const [cursors, setCursors] = useState(['0']);
  const after = cursors[cursors.length - 1];
  const entries = useSupportRead(useCallback((signal) => readEntries(id, after, signal), [id, after]));
  const [body, setBody] = useState('');
  const [nextState, setNextState] = useState<TicketState | ''>('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const inFlight = useRef(false);
  const pending = useRef<{ signature: string; key: string; form: TicketChange } | null>(null);
  const ticket = data.value?.ticket;
  const refresh = () => {
    data.refresh();
    entries.refresh();
  };
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (!ticket || inFlight.current || !body.trim()) return;
    const signature = JSON.stringify({ body: body.trim(), status: nextState });
    if (pending.current?.signature !== signature)
      pending.current = {
        signature,
        key: ticketRequestKey(),
        form: { expectedVersion: ticket.version, body: body.trim(), ...(nextState ? { status: nextState } : {}) },
      };
    inFlight.current = true;
    setBusy(true);
    setError('');
    try {
      await changeTicket(id, pending.current.form, pending.current.key);
      pending.current = null;
      setBody('');
      setNextState('');
      setCursors(['0']);
      refresh();
    } catch (failure) {
      const error = failure as ApiError;
      setError(error.message || '保存处理记录失败');
      if (error.status === 409) {
        pending.current = null;
        refresh();
      }
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }
  return (
    <>
      <div className="page-title">
        <div>
          <h1>工单详情</h1>
          <p>#{id}</p>
        </div>
        <Link className="outline" to="/support-tickets">
          返回工单列表
        </Link>
      </div>
      <StatusMessage busy={data.busy} error={data.error} retry={data.refresh} />
      {data.value && (
        <>
          <TicketOverview detail={data.value} busy={busy} refresh={refresh} />
          <TicketTimeline
            page={entries.value}
            busy={entries.busy}
            error={entries.error}
            previous={cursors.length > 1}
            refresh={entries.refresh}
            newer={() => setCursors((value) => value.slice(0, -1))}
            older={() => {
              if (entries.value?.nextAfter) setCursors((value) => [...value, entries.value!.nextAfter!]);
            }}
          />
          {user && hasPermission(user, 'support:write') && (
            <form className="panel support-form" onSubmit={submit}>
              <h2>更新处理情况</h2>
              <InputField label="处理记录或状态变更原因">
                <textarea
                  required
                  maxLength={2000}
                  rows={4}
                  value={body}
                  onChange={(event) => setBody(event.target.value)}
                  disabled={busy}
                />
              </InputField>
              <InputField label="处理状态">
                <select
                  aria-label="处理状态"
                  value={nextState}
                  onChange={(event) => setNextState(event.target.value as TicketState | '')}
                  disabled={busy}
                >
                  <option value="">仅追加记录</option>
                  {Object.entries(ticketStates)
                    .filter(([state]) => state !== ticket!.status)
                    .map(([state, label]) => (
                      <option key={state} value={state}>
                        {label}
                      </option>
                    ))}
                </select>
              </InputField>
              {error && (
                <p role="alert" className="error">
                  {error}
                </p>
              )}
              <button className="primary" disabled={busy}>
                {busy ? '正在保存…' : '保存处理记录'}
              </button>
            </form>
          )}
        </>
      )}
      <SupportTicketEvidence id={id} ticket={ticket} refresh={refresh} />
      <SupportTicketWorkflows id={id} ticket={ticket} refresh={refresh} />
    </>
  );
}
