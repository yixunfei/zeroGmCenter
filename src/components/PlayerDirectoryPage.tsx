import { useCallback, useState, type ReactNode } from 'react';
import { Link, useParams } from 'react-router-dom';
import { hasPermission, useAuth } from '../auth';
import { StatusMessage } from '../dataPlatform/components/Primitives';
import { useScope } from '../scope';
import { GamePlayerPanel } from './GamePlayerPanel';
import { useLatestRead } from './useLatestRead';
import {
  gamePlayerReceiptIdentity,
  itemGrantReceiptScope,
  playerCommandReceiptScope,
} from './gamePlayerReceiptStorage';
import {
  playerActivity,
  playerOrders,
  readPlayer,
  searchPlayers,
  type PlayerHistory,
  type PlayerRecord,
} from '../playerApi';

function Pager({
  page,
  more,
  busy,
  onChange,
}: {
  page: number;
  more: boolean;
  busy: boolean;
  onChange: (page: number) => void;
}) {
  return (
    <div className="toolbar">
      <button type="button" className="outline" disabled={busy || page === 0} onClick={() => onChange(page - 1)}>
        上一页
      </button>
      <span>第 {page + 1} 页</span>
      <button type="button" className="outline" disabled={busy || !more} onClick={() => onChange(page + 1)}>
        下一页
      </button>
    </div>
  );
}

function PlayerTable({ rows }: { rows: PlayerRecord[] }) {
  return (
    <div className="table-scroll">
      <table aria-label="玩家列表">
        <thead>
          <tr>
            <th>玩家 ID</th>
            <th>账号</th>
            <th>昵称</th>
            <th>状态</th>
            <th>等级</th>
            <th>金币</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((player, index) => (
            <tr key={player.id ?? index}>
              <td>
                {player.id !== undefined && /^\d+$/.test(String(player.id)) ? (
                  <Link to={`/players/${player.id}`}>{player.id}</Link>
                ) : (
                  (player.id ?? '—')
                )}
              </td>
              <td>{player.accountId ?? '—'}</td>
              <td>{player.nickname ?? '—'}</td>
              <td>{player.status ?? '—'}</td>
              <td>{player.level ?? '—'}</td>
              <td>{player.gold ?? '—'}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

export function PlayerDirectoryPage() {
  const { gameId, environmentId, games, environments } = useScope();
  const { user } = useAuth();
  if (gameId != null && environmentId != null) {
    const receiptIdentity = gamePlayerReceiptIdentity(user, gameId, environmentId);
    const receiptScope = receiptIdentity && itemGrantReceiptScope(...receiptIdentity);
    const gameLabel = games.find((game) => game.id === gameId)?.name ?? `游戏 #${gameId}`;
    const environmentLabel =
      environments.find((environment) => environment.id === environmentId)?.name ?? `环境 #${environmentId}`;
    return (
      <GamePlayerPanel
        key={receiptScope ?? `${gameId}:${environmentId}`}
        receiptScope={receiptScope}
        commandReceiptScope={receiptIdentity && playerCommandReceiptScope(...receiptIdentity)}
        scopeLabel={`${gameLabel} · ${environmentLabel}`}
      />
    );
  }
  return <TenantPlayerDirectory />;
}

function TenantPlayerDirectory() {
  const [draft, setDraft] = useState('');
  const [request, setRequest] = useState({ search: '', page: 0 });
  const data = useLatestRead(useCallback((signal) => searchPlayers(request.search, request.page, signal), [request]));
  return (
    <>
      <div className="page-title">
        <div>
          <h1>玩家查询</h1>
          <p>租户账号与历史记录</p>
        </div>
      </div>
      <section className="panel table-panel" aria-label="玩家查询结果">
        <form
          className="toolbar"
          onSubmit={(event) => {
            event.preventDefault();
            setRequest({ search: draft.trim(), page: 0 });
          }}
        >
          <label className="search">
            <input
              type="search"
              aria-label="搜索玩家"
              placeholder="玩家 ID、账号或昵称"
              maxLength={100}
              value={draft}
              onChange={(event) => setDraft(event.target.value)}
            />
          </label>
          <button type="submit" className="primary">
            搜索
          </button>
          <button type="button" className="outline" onClick={data.refresh}>
            刷新
          </button>
        </form>
        <StatusMessage busy={data.busy} error={data.error} retry={data.refresh} />
        {data.value && (
          <>
            {data.value.items.length ? <PlayerTable rows={data.value.items} /> : <p>未找到玩家</p>}
            <p className="pagination" role="status">
              共 {data.value.total} 名玩家
            </p>
          </>
        )}
        <Pager
          page={request.page}
          more={!!data.value && (request.page + 1) * data.value.pageSize < data.value.total}
          busy={data.busy}
          onChange={(page) => setRequest((current) => ({ ...current, page }))}
        />
      </section>
    </>
  );
}

function HistoryTable<T>({
  id,
  title,
  headers,
  load,
  cells,
}: {
  id: string;
  title: string;
  headers: string[];
  load: (id: string, page: number, signal?: AbortSignal) => Promise<PlayerHistory<T>>;
  cells: (record: T) => ReactNode[];
}) {
  const [page, setPage] = useState(0);
  const data = useLatestRead(useCallback((signal) => load(id, page, signal), [load, id, page]));
  return (
    <section className="panel table-panel" aria-label={title}>
      <div className="toolbar">
        <h3>{title}</h3>
      </div>
      <StatusMessage busy={data.busy} error={data.error} retry={data.refresh} />
      {data.value &&
        (data.value.items.length ? (
          <div className="table-scroll">
            <table>
              <thead>
                <tr>
                  {headers.map((name) => (
                    <th key={name}>{name}</th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {data.value.items.map((item, index) => (
                  <tr key={index}>
                    {cells(item).map((cell, column) => (
                      <td key={column}>{cell ?? '—'}</td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <p>暂无记录</p>
        ))}
      <Pager page={page} more={!!data.value?.hasMore} busy={data.busy} onChange={setPage} />
    </section>
  );
}

export function PlayerProfilePage() {
  const { id = '' } = useParams();
  const { user } = useAuth();
  const data = useLatestRead(useCallback((signal) => readPlayer(id, signal), [id]));
  const player = data.value;
  return (
    <>
      <div className="page-title">
        <h1>玩家详情</h1>
        {user && hasPermission(user, 'support:read') && hasPermission(user, 'support:write') && (
          <Link to={`/support-tickets/new?playerId=${encodeURIComponent(id)}`} className="primary">
            建立工单
          </Link>
        )}
        <Link to="/players" className="outline">
          返回玩家列表
        </Link>
      </div>
      <StatusMessage busy={data.busy} error={data.error} retry={data.refresh} />
      {player && (
        <>
          <section className="panel detail" aria-label="玩家基础信息">
            <h3>{player.nickname || '玩家信息'}</h3>
            {(
              [
                ['玩家 ID', player.id],
                ['账号', player.accountId],
                ['等级', player.level],
                ['金币', player.gold],
                ['账号状态', player.status],
              ] as const
            ).map(([label, value]) => (
              <div key={label}>
                <span>{label}</span>
                <b>{value ?? '—'}</b>
              </div>
            ))}
          </section>
          {user && hasPermission(user, 'analytics:read') && (
            <HistoryTable
              key={`activity-${id}`}
              id={id}
              title="玩家活动"
              headers={['事件', '时间', '渠道', '地区']}
              load={playerActivity}
              cells={(event) => [event.name, event.time, event.channel, event.region]}
            />
          )}
          {user && hasPermission(user, 'payments:read') && (
            <HistoryTable
              key={`orders-${id}`}
              id={id}
              title="充值订单"
              headers={['订单号', '金额', '币种', '状态', '时间', '关联']}
              load={playerOrders}
              cells={(order) => [
                order.transactionId,
                order.amount,
                order.currency,
                order.status,
                order.time,
                order.transactionId && hasPermission(user, 'support:read') && hasPermission(user, 'support:write') ? (
                  <Link
                    to={`/support-tickets/new?playerId=${encodeURIComponent(id)}&order=${encodeURIComponent(order.transactionId)}`}
                  >
                    关联工单
                  </Link>
                ) : (
                  '—'
                ),
              ]}
            />
          )}
        </>
      )}
    </>
  );
}
