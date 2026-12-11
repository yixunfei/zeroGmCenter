import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import type { ApiError } from '../apiClient';
import { parseCommandId } from '../commandId';
import { StatusMessage } from '../dataPlatform/components/Primitives';
import {
  type ItemGrantBatch,
  type ItemGrantBatchDraft,
  type ItemGrantBatchPreview,
  previewItemGrantBatch,
  submitItemGrantBatch,
} from '../playerApi';
import { commandStatusLabel } from './PageCommandConfirmation';
import { rememberReceipt } from './gamePlayerReceiptStorage';

export function ItemGrantBatchConfirmation({
  draft,
  requestKey,
  receiptScope,
  resumePreview,
  onClose,
}: {
  draft: ItemGrantBatchDraft;
  requestKey: string;
  receiptScope?: string;
  resumePreview?: ItemGrantBatchPreview;
  onClose: (unconfirmedPreview?: ItemGrantBatchPreview) => void;
}) {
  const [preview, setPreview] = useState(resumePreview);
  const [batch, setBatch] = useState<ItemGrantBatch>();
  const batchId = parseCommandId(batch?.idText ?? batch?.id);
  const [busy, setBusy] = useState(!resumePreview);
  const [error, setError] = useState(resumePreview ? '上次提交未取得受理回执。重试将沿用原申请。' : '');
  const [unconfirmed, setUnconfirmed] = useState(!!resumePreview);
  const [retry, setRetry] = useState(0);
  const submit = useRef<AbortController>(null);
  useEffect(() => {
    if (resumePreview) return;
    const controller = new AbortController();
    const { signal } = controller;
    previewItemGrantBatch(draft, signal)
      .then((result) => {
        if (!signal.aborted) setPreview(result);
      })
      .catch((failure: Error) => {
        if (!signal.aborted) setError(failure.message);
      })
      .finally(() => {
        if (!signal.aborted) setBusy(false);
      });
    return () => controller.abort();
  }, [draft, retry, resumePreview]);
  useEffect(() => () => submit.current?.abort(), []);

  async function confirm() {
    if (!preview || submit.current) return;
    const controller = new AbortController();
    submit.current = controller;
    setBusy(true);
    setError('');
    rememberReceipt(receiptScope, requestKey, true);
    try {
      const result = await submitItemGrantBatch({ draft, preview }, requestKey, controller.signal);
      if (!result?.id || !result.totals) throw new Error('未取得发奖批次受理回执');
      if (!controller.signal.aborted) {
        setBatch(result);
        if (parseCommandId(result.idText ?? result.id)) rememberReceipt(receiptScope, requestKey, false);
      }
    } catch (failure) {
      if (!controller.signal.aborted) {
        const reason = failure instanceof Error ? failure.message : '发奖批次提交失败';
        const status = (failure as ApiError | null)?.status;
        if (status === undefined || status === 408 || status >= 500) setUnconfirmed(true);
        else if (!unconfirmed) rememberReceipt(receiptScope, requestKey, false);
        setError(`${reason}。重试将沿用原申请。`);
      }
    } finally {
      submit.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  return (
    <section className="panel" aria-label="发奖批次确认">
      <h3>发奖批次确认</h3>
      <StatusMessage
        busy={busy}
        error={error}
        retry={
          preview
            ? () => void confirm()
            : () => {
                setBusy(true);
                setError('');
                setRetry((value) => value + 1);
              }
        }
      />
      {batch ? (
        <>
          <p role="status">
            {batchId ? `批次 #${batchId} 已受理` : '批次已受理，编号暂不可用'}
            {Object.entries(batch.totals).map(([status, count]) => ` · ${commandStatusLabel(status)} ${count}`)}
          </p>
          {batchId && <Link to={`/commands?itemGrantBatch=${batchId}`}>查看发奖批次</Link>}
        </>
      ) : (
        preview && (
          <>
            <p>
              {preview.targets.length} 个角色，每个角色发放 {draft.quantity} 件物品 {draft.itemId}
            </p>
            <p>{draft.reason}</p>
            <ul>
              {preview.targets.map((target) => (
                <li key={target.characterId}>{target.characterId}</li>
              ))}
            </ul>
            <button type="button" className="primary" disabled={busy} onClick={() => void confirm()}>
              确认并申请批次审批
            </button>
          </>
        )
      )}
      <button
        type="button"
        className="outline"
        disabled={!!submit.current}
        onClick={() => onClose(unconfirmed && !batch ? preview : undefined)}
      >
        {batch || (preview && error) ? '关闭' : '取消'}
      </button>
    </section>
  );
}
