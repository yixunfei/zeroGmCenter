import { TicketIdentityFields } from './SupportTicketViews';
import { useCallback, useRef, useState, type FormEvent } from 'react';
import { Link, useNavigate, useSearchParams } from 'react-router-dom';
import { ClipboardPlus, RefreshCw } from 'lucide-react';
import { hasPermission, useAuth } from '../auth';
import { InputField, StatusMessage } from '../dataPlatform/components/Primitives';
import { useScope } from '../scope';
import {
  createTicket,
  listTickets,
  ticketRequestKey,
  ticketStates,
  validTicketId,
  type TicketDraft,
} from './supportApi';
import { useSupportRead } from './useSupportRead';
import './support.css';

export function SupportTicketsPage() {
  const { user } = useAuth();
  const scope = useScope();
  return <TicketList key={`${user?.tenantId}:${user?.username}:${scope.gameId}:${scope.environmentId}`} />;
}

function TicketList() {
  const { user } = useAuth();
  const [state, setState] = useState('');
  const [cursors, setCursors] = useState(['0']);
  const after = cursors[cursors.length - 1];
  const data = useSupportRead(useCallback((signal) => listTickets(state, after, signal), [state, after]));
  return (
    <>
      <div className="page-title">
        <div>
          <h1>客服工单</h1>
          <p>关联玩家与业务记录，保留处理过程</p>
        </div>
        {user && hasPermission(user, 'support:write') && hasPermission(user, 'players:read') && (
          <Link className="primary support-action" to="/support-tickets/new">
            <ClipboardPlus size={17} />
            建立工单
          </Link>
        )}
      </div>
      <section className="panel table-panel" aria-label="客服工单列表">
        <div className="toolbar">
          <label>
            处理状态{' '}
            <select
              value={state}
              onChange={(event) => {
                setState(event.target.value);
                setCursors(['0']);
              }}
            >
              <option value="">全部状态</option>
              {Object.entries(ticketStates).map(([key, label]) => (
                <option key={key} value={key}>
                  {label}
                </option>
              ))}
            </select>
          </label>
          <button className="outline support-action" onClick={data.refresh}>
            <RefreshCw size={16} />
            刷新
          </button>
        </div>
        <StatusMessage busy={data.busy} error={data.error} retry={data.refresh} />
        {data.value &&
          (data.value.items.length ? (
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    <th>工单</th>
                    <th>状态</th>
                    <th>建立人</th>
                    <th>最后更新</th>
                  </tr>
                </thead>
                <tbody>
                  {data.value.items.map((ticket) => (
                    <tr key={ticket.id}>
                      <td>
                        <Link to={`/support-tickets/${ticket.id}`}>
                          <span className="support-number">#{ticket.id}</span> {ticket.title}
                        </Link>
                      </td>
                      <td>{ticketStates[ticket.status]}</td>
                      <td>{ticket.createdBy}</td>
                      <td>{new Date(ticket.updatedAt).toLocaleString()}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : (
            <p className="support-empty">当前没有符合条件的工单</p>
          ))}
        <div className="toolbar">
          <button
            className="outline"
            disabled={data.busy || cursors.length === 1}
            onClick={() => setCursors((value) => value.slice(0, -1))}
          >
            上一页
          </button>
          <span>第 {cursors.length} 页</span>
          <button
            className="outline"
            disabled={data.busy || !data.value?.nextAfter}
            onClick={() => {
              if (data.value?.nextAfter) setCursors((value) => [...value, data.value!.nextAfter!]);
            }}
          >
            下一页
          </button>
        </div>
      </section>
    </>
  );
}

export function SupportTicketCreatePage() {
  const [params] = useSearchParams();
  const { user } = useAuth();
  return (
    <TicketCreate
      key={`${user?.tenantId}:${user?.username}:${params.toString()}`}
      player={params.get('playerId') ?? ''}
      order={params.get('order') ?? ''}
    />
  );
}

function TicketCreate({ player, order }: { player: string; order: string }) {
  const { user } = useAuth();
  const navigate = useNavigate();
  const [draft, setDraft] = useState({
    playerId: player,
    orderTransactionId: order,
    commandTaskId: '',
    title: '',
    description: '',
  });
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const pending = useRef<{ signature: string; key: string } | null>(null);
  const inFlight = useRef(false);
  const writable = !!user && hasPermission(user, 'support:write') && hasPermission(user, 'players:read');
  function set(key: keyof typeof draft, value: string) {
    setDraft((current) => ({ ...current, [key]: value }));
  }
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (inFlight.current || !writable) return;
    if (
      !validTicketId(draft.playerId) ||
      (draft.commandTaskId && !validTicketId(draft.commandTaskId)) ||
      !draft.title.trim()
    ) {
      setError('请填写正确的玩家 ID、标题和可选命令任务 ID');
      return;
    }
    const body: TicketDraft = {
      playerId: draft.playerId,
      title: draft.title.trim(),
      description: draft.description.trim(),
      ...(draft.orderTransactionId ? { orderTransactionId: draft.orderTransactionId } : {}),
      ...(draft.commandTaskId ? { commandTaskId: draft.commandTaskId } : {}),
    };
    const signature = JSON.stringify(body);
    if (pending.current?.signature !== signature) pending.current = { signature, key: ticketRequestKey() };
    inFlight.current = true;
    setBusy(true);
    setError('');
    try {
      const result = await createTicket(body, pending.current.key);
      navigate(`/support-tickets/${result.ticket.id}`);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '建立工单失败');
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }
  return (
    <>
      <div className="page-title">
        <div>
          <h1>建立工单</h1>
          <p>记录反馈与关联，后续操作仍按原审批流程处理</p>
        </div>
        <Link className="outline" to="/support-tickets">
          返回工单列表
        </Link>
      </div>
      {!writable ? (
        <p role="alert">当前账号没有建立工单的权限</p>
      ) : (
        <form className="panel support-form" onSubmit={submit}>
          <TicketIdentityFields draft={draft} busy={busy} onChange={set} />
          {user && hasPermission(user, 'payments:read') && (
            <InputField label="关联订单号（选填）" hint="订单必须属于该玩家">
              <input
                maxLength={255}
                value={draft.orderTransactionId}
                onChange={(event) => set('orderTransactionId', event.target.value)}
                disabled={busy}
              />
            </InputField>
          )}
          {user && hasPermission(user, 'command:read') && (
            <InputField label="关联命令任务 ID（选填）" hint="关联仅供追踪，不会提交、审批或执行该命令">
              <input
                inputMode="numeric"
                value={draft.commandTaskId}
                onChange={(event) => set('commandTaskId', event.target.value)}
                disabled={busy}
              />
            </InputField>
          )}
          {error && (
            <p role="alert" className="error">
              {error}
            </p>
          )}
          <div className="toolbar">
            <button type="submit" className="primary" disabled={busy}>
              {busy ? '正在建立…' : '确认建立工单'}
            </button>
          </div>
        </form>
      )}
    </>
  );
}
