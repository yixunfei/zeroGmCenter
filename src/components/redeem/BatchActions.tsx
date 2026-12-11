import { useState } from 'react';
import { approveRedeemCodeBatch, extendRedeemCodeBatch, rejectRedeemCodeBatch } from '../../adminApi';
import { apiClient } from '../../apiClient';
import { hasPermission, useAuth } from '../../auth';
import { downloadText } from '../../download';
import { useNotice } from '../../notifications';
import type { RedeemBatch } from './types';

type Props = { batch: RedeemBatch; inspect: (batch: RedeemBatch) => void; reload: () => Promise<void> };
export function BatchActions({ batch, inspect, reload }: Props) {
  const { user } = useAuth();
  const notice = useNotice();
  const [busy, setBusy] = useState(false);
  const perform = async (action: () => Promise<unknown>, message: string, refresh = true) => {
    setBusy(true);
    try {
      await action();
      notice.success(message);
      if (refresh) await reload();
    } catch (failure) {
      notice.error(failure, '操作失败');
    } finally {
      setBusy(false);
    }
  };
  const exportBatch = () =>
    perform(
      async () => {
        const base = batch.gameEnvironmentId ? '/api/redeem-codes' : '/api/operations/redeem-codes';
        const content = await apiClient<string>(`${base}/batches/${batch.id}/export`, {
          responseType: 'text',
        });
        downloadText(content, `redeem-codes-${batch.id}.csv`, 'text/csv;charset=utf-8');
      },
      '兑换码已导出',
      false,
    );
  const reject = () => {
    const reason = window.prompt('请输入拒绝原因');
    if (reason !== null) void perform(() => rejectRedeemCodeBatch(batch.id, reason || '运营拒绝'), '批次已拒绝');
  };
  const extend = () => {
    const value = window.prompt('请输入新的过期时间（ISO，例如 2026-12-31T23:59:59Z）');
    if (value) void perform(() => extendRedeemCodeBatch(batch.id, value), '批次已延期');
  };
  const invalidate = () => {
    if (window.confirm('确定作废整个批次吗？'))
      void perform(
        () =>
          apiClient(`/api/redeem-codes/batches/${batch.id}/invalidate`, {
            method: 'POST',
            body: JSON.stringify({ reason: '运营人员作废' }),
          }),
        '批次已作废',
      );
  };
  return (
    <>
      <button className="outline" onClick={() => inspect(batch)}>
        统计
      </button>
      <button className="outline" disabled={busy} onClick={exportBatch}>
        导出
      </button>
      {batch.status === 'APPROVAL_PENDING' && user && hasPermission(user, 'redeem:approve') && (
        <>
          <button
            className="outline"
            disabled={busy}
            onClick={() => perform(() => approveRedeemCodeBatch(batch.id), '批次已批准')}
          >
            批准
          </button>
          <button className="outline" disabled={busy} onClick={reject}>
            拒绝
          </button>
        </>
      )}
      {batch.status === 'ENABLED' && (
        <button className="outline" disabled={busy} onClick={extend}>
          延期
        </button>
      )}
      {batch.status !== 'INVALIDATED' && batch.status !== 'APPROVAL_PENDING' && (
        <button className="outline" disabled={busy} onClick={invalidate}>
          作废
        </button>
      )}
    </>
  );
}
