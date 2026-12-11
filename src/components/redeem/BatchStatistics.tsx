import { useEffect, useRef, useState } from 'react';
import { useNotice } from '../../notifications';
import { resourceRequest } from '../enterprise/useResourceList';
import type { BatchStats, RedeemBatch } from './types';

export function useBatchStatistics() {
  const [selected, setSelected] = useState<RedeemBatch | null>(null);
  const [stats, setStats] = useState<BatchStats | null>(null);
  const revision = useRef(0);
  const { error } = useNotice();
  useEffect(
    () => () => {
      revision.current += 1;
    },
    [],
  );
  const close = () => {
    revision.current += 1;
    setSelected(null);
    setStats(null);
  };
  const inspect = async (batch: RedeemBatch) => {
    const current = ++revision.current;
    setSelected(batch);
    setStats(null);
    try {
      const result = await resourceRequest<BatchStats>(`/api/redeem-codes/batches/${batch.id}/stats`);
      if (current === revision.current) setStats(result);
    } catch (failure) {
      if (current === revision.current) error(failure, '统计加载失败');
    }
  };
  return { selected, stats, close, inspect };
}

export function BatchStatistics({ selected, stats, close }: ReturnType<typeof useBatchStatistics>) {
  if (!selected) return null;
  return (
    <section className="panel schedule-history">
      <div className="panel-head">
        <h3>批次统计：{selected.name}</h3>
        <button className="outline" onClick={close}>
          关闭
        </button>
      </div>
      {stats && (
        <div className="stats">
          <div className="stat">
            <div>
              <span>生成数量</span>
              <b>{stats.quantity}</b>
            </div>
          </div>
          <div className="stat">
            <div>
              <span>已使用次数</span>
              <b>{stats.usedCount}</b>
            </div>
          </div>
          {selected.gameEnvironmentId != null && (
            <div className="stat">
              <div>
                <span>待结算次数</span>
                <b>{stats.reservedCount ?? 0}</b>
              </div>
            </div>
          )}
          <div className="stat">
            <div>
              <span>可用数量</span>
              <b>{stats.available}</b>
            </div>
          </div>
        </div>
      )}
    </section>
  );
}
