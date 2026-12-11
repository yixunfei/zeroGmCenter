import { InputField, StatusMessage } from '../dataPlatform/components/Primitives';
import { ticketStates, type TicketDetail, type TicketDraft, type TicketEntry, type TicketPage } from './supportApi';

export function TicketOverview({
  detail,
  busy,
  refresh,
}: {
  detail: TicketDetail;
  busy: boolean;
  refresh: () => void;
}) {
  const ticket = detail.ticket;
  return (
    <section className="panel support-overview">
      <div className="toolbar">
        <h2>{ticket.title}</h2>
        <span className="support-state">{ticketStates[ticket.status]}</span>
        <button type="button" className="outline" disabled={busy} onClick={refresh}>
          刷新详情
        </button>
      </div>
      <p className="support-meta">
        {ticket.createdBy} · {new Date(ticket.createdAt).toLocaleString()}
      </p>
      <p className="support-prose">{detail.description || '未填写问题描述'}</p>
      <div className="support-links" aria-label="关联业务记录">
        {detail.links.map((link) => (
          <div className="support-linked" key={link.kind}>
            <h3>{{ PLAYER: '关联玩家', ORDER: '关联订单', COMMAND: '关联命令' }[link.kind]}</h3>
            {!link.available ? (
              <p>关联记录当前不可查看</p>
            ) : (
              <dl>
                {Object.entries({
                  id: 'ID',
                  nickname: '昵称',
                  accountId: '账号',
                  transactionId: '订单号',
                  amount: '金额',
                  currency: '币种',
                  status: '状态',
                }).flatMap(([key, label]) => {
                  const value = link.record[key];
                  return value === null || value === undefined
                    ? []
                    : [
                        <div key={key}>
                          <dt>{label}</dt>
                          <dd>{String(value)}</dd>
                        </div>,
                      ];
                })}
              </dl>
            )}
          </div>
        ))}
      </div>
    </section>
  );
}

type TimelineProps = {
  page?: TicketPage<TicketEntry>;
  busy: boolean;
  error?: string;
  previous: boolean;
  refresh: () => void;
  newer: () => void;
  older: () => void;
};
export function TicketTimeline({ page, busy, error, previous, refresh, newer, older }: TimelineProps) {
  return (
    <section className="panel support-overview" aria-label="处理记录">
      <h2>处理记录</h2>
      <StatusMessage busy={busy} error={error} retry={refresh} />
      {page &&
        (page.items.length ? (
          <ol className="support-timeline">
            {page.items.map((entry) => (
              <li key={entry.id}>
                <div className="support-meta">
                  {entry.actor} · {new Date(entry.createdAt).toLocaleString()}
                  {entry.toStatus && (
                    <>
                      {' '}
                      · {ticketStates[entry.fromStatus!]} → {ticketStates[entry.toStatus]}
                    </>
                  )}
                </div>
                <p className="support-prose">{entry.body}</p>
              </li>
            ))}
          </ol>
        ) : (
          <p>尚无处理记录</p>
        ))}
      <div className="toolbar">
        <button className="outline" disabled={busy || !previous} onClick={newer}>
          较新记录
        </button>
        <button className="outline" disabled={busy || !page?.nextAfter} onClick={older}>
          更早记录
        </button>
      </div>
    </section>
  );
}

type IdentityField = 'playerId' | 'title' | 'description';
export function TicketIdentityFields({
  draft,
  busy,
  onChange,
}: {
  draft: Pick<TicketDraft, IdentityField>;
  busy: boolean;
  onChange: (key: IdentityField, value: string) => void;
}) {
  return (
    <>
      <InputField label="玩家 ID" hint="使用租户玩家目录中的 ID">
        <input
          required
          inputMode="numeric"
          value={draft.playerId}
          onChange={(event) => onChange('playerId', event.target.value)}
          disabled={busy}
        />
      </InputField>
      <InputField label="标题">
        <input
          required
          maxLength={120}
          value={draft.title}
          onChange={(event) => onChange('title', event.target.value)}
          disabled={busy}
        />
      </InputField>
      <InputField label="问题描述">
        <textarea
          maxLength={4000}
          rows={5}
          value={draft.description}
          onChange={(event) => onChange('description', event.target.value)}
          disabled={busy}
        />
      </InputField>
    </>
  );
}
