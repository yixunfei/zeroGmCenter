import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import type { ApiError } from '../../apiClient';
import { hasPermission, useAuth } from '../../auth';
import { parseCommandId } from '../../commandId';
import { StatusMessage } from '../../dataPlatform/components/Primitives';
import { decideCommand } from '../../enterpriseApi';
import {
  type ItemGrantBatch,
  type ItemGrantBatchConfirmation,
  type ItemGrantTargetResult,
  decideItemGrantBatch,
  getItemGrantBatch,
  previewItemGrantRetry,
  submitItemGrantRetry,
} from '../../playerApi';
import { rememberReceipt, type GamePlayerReceiptNavigation } from '../gamePlayerReceiptStorage';
import { QueryPage as Layout } from '../index';
import { commandStatusLabel } from '../PageCommandConfirmation';

type Retry = {
  target: ItemGrantTargetResult;
  taskId: string;
  reason: string;
  confirmation?: ItemGrantBatchConfirmation;
};

export function ItemGrantBatchReview({ id, receipt }: { id: string; receipt?: GamePlayerReceiptNavigation }) {
  const { user } = useAuth();
  const [batch, setBatch] = useState<ItemGrantBatch>();
  const [revision, reload] = useState(0);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState('');
  const [reason, setReason] = useState('');
  const [retry, setRetry] = useState<Retry>();
  const [receiptCheck, setReceiptCheck] = useState<{ taskId: string; status?: string }>();
  const checkingReceipt = useRef<AbortController>(null);
  useEffect(() => () => checkingReceipt.current?.abort(), []);
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    getItemGrantBatch(id, signal)
      .then((record) => {
        if (signal.aborted) return;
        if (!record?.totals || !Array.isArray(record.targets) || parseCommandId(record.idText ?? record.id) !== id)
          throw new Error('受理回执与批次详情不匹配');
        setBatch(record);
        if (receipt) rememberReceipt(receipt.scope, receipt.requestKey, false);
      })
      .catch((failure: ApiError) => {
        if (signal.aborted) return;
        if (failure.status === 401 || failure.status === 403) {
          setBatch(undefined);
          setRetry(undefined);
          setReceiptCheck(undefined);
        }
        setError(failure.message);
      })
      .finally(() => {
        if (!signal.aborted) setBusy(false);
      });
    return () => controller.abort();
  }, [id, revision, receipt]);

  const pending = batch?.targets.filter(({ status }) => status === 'PENDING_APPROVAL') ?? [];
  const canReview =
    !!user &&
    hasPermission(user, 'command:approve') &&
    pending.length > 0 &&
    pending.every((target) => target.requestedBy !== user.username);
  const canRetry = !!user && hasPermission(user, 'command:submit');
  const refresh = () => {
    setError('');
    setBusy(true);
    reload((value) => value + 1);
  };

  async function reconcileTarget(taskId: string) {
    if (busy || checkingReceipt.current) return;
    const controller = new AbortController();
    checkingReceipt.current = controller;
    const { signal } = controller;
    setReceiptCheck({ taskId });
    setError('');
    setBusy(true);
    try {
      const updated = await decideCommand(taskId, 'reconcile-item-grant', undefined, signal);
      if (signal.aborted) return;
      if (!updated?.status || parseCommandId(updated.idText ?? updated.id) !== taskId)
        throw new Error('回执核对结果与原任务不匹配');
      setReceiptCheck({ taskId, status: updated.status });
      refresh();
    } catch (failure) {
      if (signal.aborted) return;
      const error = failure as ApiError;
      if (error.status === 401 || error.status === 403) {
        setBatch(undefined);
        setRetry(undefined);
      }
      setReceiptCheck(undefined);
      setError(error.message);
      setBusy(false);
    } finally {
      if (checkingReceipt.current === controller) checkingReceipt.current = null;
    }
  }

  async function decide(decision: 'approve' | 'reject') {
    setBusy(true);
    setError('');
    try {
      setBatch(await decideItemGrantBatch(id, decision, reason.trim()));
      setReason('');
    } catch (failure) {
      setError((failure as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function retryTarget() {
    if (!retry) return;
    const { taskId } = retry;
    setBusy(true);
    setError('');
    try {
      if (retry.confirmation) {
        setBatch(await submitItemGrantRetry(id, taskId, retry.confirmation));
        setRetry(undefined);
      } else {
        const confirmation = await previewItemGrantRetry(id, taskId, retry.reason.trim());
        setRetry({ ...retry, confirmation });
      }
    } catch (failure) {
      setError((failure as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Layout title={`发奖批次 #${id}`} description="每个角色有独立的审批任务和发放结果。">
      <div className="toolbar">
        <Link to="/commands">返回命令中心</Link>
        <button type="button" className="outline" disabled={busy} onClick={refresh}>
          刷新批次
        </button>
      </div>
      <StatusMessage busy={busy} error={error} retry={refresh} />
      {receiptCheck?.status && (
        <p role="status">
          任务 #{receiptCheck.taskId} · {commandStatusLabel(receiptCheck.status)}
        </p>
      )}
      {batch && (
        <>
          <p>
            游戏 #{batch.gameId} · 环境 #{batch.environmentId} · 申请人 {batch.submitter}
          </p>
          <p aria-label="当前目标状态">
            {Object.entries(batch.totals)
              .map(([status, count]) => `${commandStatusLabel(status)} ${count}`)
              .join(' · ')}
          </p>
          <div className="table-scroll">
            <table aria-label="发奖批次明细">
              <thead>
                <tr>
                  <th>角色</th>
                  <th>物品</th>
                  <th>数量</th>
                  <th>原因</th>
                  <th>状态</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {batch.targets.map((target) => {
                  const taskId = parseCommandId(target.taskIdText ?? target.taskId);
                  const previousTaskId = parseCommandId(target.previousTaskIdText ?? target.previousTaskId);
                  return (
                    <tr key={taskId ?? target.operationId}>
                      <td>{target.characterId}</td>
                      <td>{target.itemId}</td>
                      <td>{target.quantity}</td>
                      <td>{target.reason}</td>
                      <td>
                        <span>{commandStatusLabel(target.status)}</span>
                        {target.resultMessage && <small>{target.resultMessage}</small>}
                      </td>
                      <td>
                        {taskId ? <Link to={`/commands?task=${taskId}`}>任务 #{taskId}</Link> : '任务编号不可用'}
                        {previousTaskId && <small>原任务 #{previousTaskId}</small>}
                        {target.operationId && (
                          <div>
                            <Link to={`/commands?${new URLSearchParams({ operationId: target.operationId })}`}>
                              操作 ID {target.operationId}
                            </Link>
                          </div>
                        )}
                        {taskId && target.canReconcileReceipt && (
                          <button
                            type="button"
                            className="outline"
                            aria-label={`核对 ${target.characterId} 的发奖回执`}
                            disabled={busy}
                            onClick={() => void reconcileTarget(taskId)}
                          >
                            {receiptCheck?.taskId === taskId && !receiptCheck.status ? '正在核对…' : '核对发奖回执'}
                          </button>
                        )}
                        {taskId && target.canRetry && canRetry && (
                          <button
                            type="button"
                            className="outline"
                            disabled={busy}
                            onClick={() => setRetry({ target, taskId, reason: '' })}
                          >
                            重发失败目标
                          </button>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          {canReview && (
            <section className="panel config-form" aria-label="发奖批次审批">
              <label>
                批次裁决说明{' '}
                <textarea maxLength={500} value={reason} onChange={(event) => setReason(event.target.value)} />
              </label>
              <div className="toolbar">
                <button type="button" className="primary" disabled={busy} onClick={() => void decide('approve')}>
                  通过待审批目标
                </button>
                <button type="button" className="danger" disabled={busy} onClick={() => void decide('reject')}>
                  驳回待审批目标
                </button>
              </div>
            </section>
          )}
          {retry && (
            <section className="panel config-form" aria-label="失败目标重发">
              <p>
                角色 {retry.target.characterId} · 物品 {retry.target.itemId} · {retry.target.quantity} 件
              </p>
              <label>
                重发原因
                <textarea
                  maxLength={500}
                  value={retry.reason}
                  disabled={busy || !!retry.confirmation}
                  onChange={(event) => setRetry({ ...retry, reason: event.target.value })}
                />
              </label>
              <div className="toolbar">
                <button
                  type="button"
                  className="primary"
                  disabled={busy || !retry.reason.trim()}
                  onClick={() => void retryTarget()}
                >
                  {retry.confirmation ? '确认并申请重发' : '预览重发'}
                </button>
                <button type="button" className="outline" disabled={busy} onClick={() => setRetry(undefined)}>
                  取消
                </button>
              </div>
            </section>
          )}
        </>
      )}
    </Layout>
  );
}
