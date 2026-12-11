import { useCallback, useEffect, useRef, useState } from 'react';
import { AlertCircle, ArrowUpCircle, LayoutDashboard, Pencil, RefreshCw, ShieldOff } from 'lucide-react';
import type { ApiError } from '../../apiClient';
import { useRemote } from '../useRemote';
import { GroupDetailsResult, type Drilldown } from '../questions/GroupDetailsResult';
import { ResultCharts } from '../questions/ResultCharts';
import { StatusMessage } from '../components/Primitives';
import { drilldownDashboardCard, getDashboard, refreshDashboard, revalidateDashboardCard } from './api';
import { CARD_STATE_LABELS, CARD_STATUS_LABELS, VISIBILITY_LABELS } from './labels';
import type { CardResult, CardView, Dashboard, RefreshResult } from './types';

const BOARD_CHANGED_MESSAGE = '看板已更新，请确认当前卡片后重新刷新。';

function withheld(result?: CardResult) {
  return result?.status === 'FORBIDDEN' || result?.status === 'DELETED' ? result.status : null;
}

/**
 * Board detail: every card renders independently. Refresh runs under a request generation: a
 * newer refresh (or unmount) aborts the previous request, and results still travel with the
 * board's game so a game switch can discard stale responses. A failed/timed-out/unreadable card
 * never clears its neighbours.
 */
export function DashboardView({
  id,
  gameId,
  onEdit,
  onChanged,
}: {
  id: number;
  gameId: number;
  onEdit: () => void;
  onChanged: () => void;
}) {
  const detail = useRemote(useCallback(() => getDashboard(id), [id]));
  const [refresh, setRefresh] = useState<{ busy: boolean; error: string; result: RefreshResult | null }>({
    busy: false,
    error: '',
    result: null,
  });
  const [revalidating, setRevalidating] = useState<number | null>(null);
  const active = useRef(true);
  const abort = useRef<AbortController | null>(null);
  useEffect(() => {
    active.current = true;
    return () => {
      active.current = false;
      abort.current?.abort();
    };
  }, []);

  const runRefresh = async (version: number) => {
    // Each refresh supersedes the previous one; the old request is cancelled, not just ignored.
    abort.current?.abort();
    const controller = new AbortController();
    abort.current = controller;
    setRefresh((current) => ({
      busy: true,
      error: '',
      result:
        current.result?.version === version
          ? { ...current.result, cards: current.result.cards.filter(withheld) }
          : null,
    }));
    try {
      const refreshed: RefreshResult = await refreshDashboard(id, controller.signal);
      // 过期结果守卫：切换游戏或已卸载时丢弃响应，不渲染旧游戏的数据。
      if (!active.current || controller.signal.aborted) return;
      if (refreshed.gameId !== gameId) {
        setRefresh((current) => ({ ...current, busy: false }));
        return;
      }
      if (refreshed.version !== version) {
        detail.refresh();
        onChanged();
      }
      setRefresh({ busy: false, error: '', result: refreshed });
    } catch (error) {
      if (active.current && !controller.signal.aborted) {
        const failure = error instanceof Error ? (error as ApiError) : undefined;
        if (failure?.status === 403 || failure?.code === 'DASHBOARD_CHANGED') {
          detail.refresh();
          onChanged();
        }
        setRefresh((current) => ({
          ...current,
          busy: false,
          error: failure?.message ?? '刷新失败',
        }));
      }
    }
  };

  const revalidate = async (cardId: number) => {
    setRevalidating(cardId);
    try {
      const updated = await revalidateDashboardCard(id, cardId);
      onChanged();
      if (!active.current) return;
      detail.refresh();
      await runRefresh(updated.version);
    } catch (error) {
      if (active.current)
        setRefresh((current) => ({ ...current, error: error instanceof Error ? error.message : '重新校验失败' }));
    } finally {
      if (active.current) setRevalidating(null);
    }
  };

  if (detail.error) return <StatusMessage error={detail.error} retry={detail.refresh} />;
  if (detail.busy || !detail.value)
    return (
      <div className="dp-workspace" aria-busy="true">
        <StatusMessage busy />
      </div>
    );
  const board = detail.value;
  const versionChanged = refresh.result !== null && refresh.result.version !== board.version;
  const results = versionChanged ? null : refresh.result?.cards;
  const byCard = new Map((results ?? []).map((card) => [card.cardId, card]));
  const refreshCurrent = () => runRefresh(board.version);
  const cardDetails =
    (cardId: number): Drilldown =>
    async (group, signal, token) => {
      try {
        return await drilldownDashboardCard(id, cardId, board.version, group, signal, token);
      } catch (error) {
        const failure = error instanceof Error ? (error as ApiError) : undefined;
        if (
          active.current &&
          !signal.aborted &&
          failure &&
          (failure.status === 403 || failure.code === 'DASHBOARD_CHANGED')
        ) {
          setRefresh((current) => ({
            busy: false,
            error: failure.message,
            result:
              failure.status === 403 && current.result?.version === board.version
                ? {
                    ...current.result,
                    cards: current.result.cards.map((card) =>
                      card.cardId === cardId
                        ? { ...card, status: 'FORBIDDEN', result: null, reason: null, latestVersion: null }
                        : card,
                    ),
                  }
                : null,
          }));
          detail.refresh();
          onChanged();
        }
        throw error;
      }
    };
  const error = refresh.error || (versionChanged ? BOARD_CHANGED_MESSAGE : '');
  return (
    <article className="dp-workspace dq-board" aria-label={`看板 ${board.name}`}>
      <BoardHeader
        board={board}
        busy={refresh.busy || revalidating != null}
        onEdit={onEdit}
        onRefresh={refreshCurrent}
      />
      <StatusMessage busy={refresh.busy} error={error} retry={refreshCurrent} />
      {results && !refresh.busy && !error && (
        <p className="dp-help" role="status">
          已按服务器并发上限刷新 {results.length} 张卡片；失败、无权与漂移的卡片不影响其他卡片。
        </p>
      )}
      <div className="dq-board-grid">
        {board.cards?.map((card) => (
          <BoardCard
            key={card.id}
            card={card}
            result={byCard.get(card.id)}
            editable={board.editable}
            revalidating={revalidating === card.id}
            onRevalidate={() => revalidate(card.id)}
            onDrilldown={cardDetails(card.id)}
          />
        ))}
      </div>
      {!board.cards?.length && <EmptyBoard editable={board.editable} />}
    </article>
  );
}

function BoardHeader({
  board,
  busy,
  onEdit,
  onRefresh,
}: {
  board: Dashboard;
  busy: boolean;
  onEdit: () => void;
  onRefresh: () => void;
}) {
  return (
    <div className="dp-section-head">
      <div>
        <h2>{board.name}</h2>
        <p>
          {board.description ? `${board.description} · ` : ''}
          {board.owner} · {VISIBILITY_LABELS[board.visibility]} · 版本 {board.version}
        </p>
      </div>
      <div className="dp-actions">
        {board.editable && (
          <button aria-label="编辑看板" onClick={onEdit}>
            <Pencil size={16} />
            编辑
          </button>
        )}
        <button aria-label="刷新看板卡片" disabled={busy} onClick={onRefresh}>
          <RefreshCw size={16} />
          刷新
        </button>
      </div>
    </div>
  );
}

function EmptyBoard({ editable }: { editable: boolean }) {
  return (
    <div className="dp-empty">
      <LayoutDashboard size={26} />
      <h3>看板还没有卡片</h3>
      <p>{editable ? '进入编辑，从本游戏的保存查询中添加卡片。' : '看板所有者还没有添加卡片。'}</p>
    </div>
  );
}

function BoardCard({
  card,
  result,
  editable,
  revalidating,
  onRevalidate,
  onDrilldown,
}: {
  card: CardView;
  result: CardResult | undefined;
  editable: boolean;
  revalidating: boolean;
  onRevalidate: () => void;
  onDrilldown: Drilldown;
}) {
  const state = withheld(result) ?? card.state;
  const drifted =
    state === 'READABLE' &&
    !result &&
    card.questionVersion != null &&
    card.latestVersion != null &&
    card.latestVersion !== card.questionVersion;
  const placeholder = state !== 'READABLE' ? CARD_STATE_LABELS[state] : null;
  const preview = result?.status === 'OK' ? result.result : null;
  return (
    <section className="dq-board-card" aria-label={placeholder ?? `卡片 ${card.title}`}>
      <header className="dq-board-card-head">
        <b>{placeholder ?? card.title}</b>
        {state === 'READABLE' && <span>{card.questionName}</span>}
        {result && (
          <em className={`dq-card-status dq-card-status-${result.status}`}>{CARD_STATUS_LABELS[result.status]}</em>
        )}
      </header>
      {placeholder ? (
        <p className="dq-card-notice">
          <ShieldOff size={15} />
          {state === 'FORBIDDEN'
            ? result?.status === 'FORBIDDEN'
              ? '刷新时没有这张卡片引用的查询的读取权限。'
              : '你没有这张卡片所引用查询的读取权限，内容已隐藏。'
            : '引用的查询已删除，请在编辑中移除这张卡片。'}
        </p>
      ) : (
        <div className="dq-board-card-body">
          {drifted && (
            <p className="dq-card-notice">
              <AlertCircle size={15} />
              查询已更新到版本 {card.latestVersion}，这张卡片仍钉在版本 {card.questionVersion}，需重新校验后才会运行。
              {editable && (
                <button type="button" disabled={revalidating} onClick={onRevalidate}>
                  <ArrowUpCircle size={14} />
                  {revalidating ? '正在重新校验…' : '一键升级'}
                </button>
              )}
            </p>
          )}
          {preview ? (
            <GroupDetailsResult
              render={(onDetails) => (
                <ResultCharts
                  result={preview}
                  initialView={card.visualization}
                  metricLabels={card.metricLabels}
                  onDetails={onDetails}
                />
              )}
              drilldown={
                preview.receipt?.drilldown
                  ? (group, signal) => onDrilldown(group, signal, preview.receipt?.drilldownToken)
                  : undefined
              }
            />
          ) : result?.status === 'DRIFTED' ? (
            <p className="dq-card-notice">
              <AlertCircle size={15} />
              查询已更新，需重新校验卡片。
              {editable && (
                <button type="button" disabled={revalidating} onClick={onRevalidate}>
                  <ArrowUpCircle size={14} />
                  {revalidating ? '正在重新校验…' : '一键升级'}
                </button>
              )}
            </p>
          ) : result?.status === 'TIMEOUT' ? (
            <p className="dq-card-notice">
              <AlertCircle size={15} />
              {result.reason ?? '等待卡片超时；查询结果未知，不代表远端已取消。'}
            </p>
          ) : result?.status === 'FAILED' ? (
            <p className="dq-card-notice">
              <AlertCircle size={15} />
              {result.reason ?? '卡片查询执行失败。'}
            </p>
          ) : (
            !drifted && <p className="dp-help">尚未刷新；点击“刷新”运行全部卡片。</p>
          )}
        </div>
      )}
    </section>
  );
}
