import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import type { ApiError } from '../apiClient';
import { parseCommandId } from '../commandId';
import {
  getCommandTaskStatus,
  previewCommand,
  submitCommand,
  type CommandPreview,
  type CommandTaskStatus,
} from '../enterpriseApi';
import { findGamePlayerCommandReceipt } from '../playerApi';
import { holdReceipt, rememberReceipt } from './gamePlayerReceiptStorage';

const statusLabels: Record<string, string> = {
  PENDING_APPROVAL: '等待审批',
  QUEUED: '排队中',
  RUNNING: '执行中',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  PARTIAL_FAILED: '部分失败',
  CANCELLED: '已取消',
  MANUAL_REVIEW: '等待人工复核',
};

export function commandStatusLabel(status: string) {
  return statusLabels[status] || status;
}

export type PageCommandRequest = {
  key: string;
  version: number;
  name: string;
  payload: Record<string, unknown>;
  requestKey: string;
  selectedTarget?: string;
};

export function PageCommandConfirmation({
  request,
  onClose,
  selectionChanged,
  receiptScope,
}: {
  request: PageCommandRequest;
  onClose: () => void;
  selectionChanged?: boolean;
  receiptScope?: string;
}) {
  const [preview, setPreview] = useState<CommandPreview>();
  const [task, setTask] = useState<CommandTaskStatus>();
  const taskId = parseCommandId(task?.idText ?? task?.id);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState('');
  const [submissionStarted, setSubmissionStarted] = useState(false);
  const [acceptance, setAcceptance] = useState<'uncertain' | 'missing'>();
  const stalePreview = selectionChanged && !submissionStarted;
  const current = useRef<AbortController | null>(null);
  useEffect(() => {
    const controller = new AbortController();
    previewCommand(request.key, request.payload, request.version, controller.signal)
      .then(({ data }) => {
        if (!controller.signal.aborted) setPreview(data);
      })
      .catch((failure: Error) => {
        if (!controller.signal.aborted) setError(failure.message);
      })
      .finally(() => {
        if (!controller.signal.aborted) setBusy(false);
      });
    return () => controller.abort();
  }, [request]);
  useEffect(() => holdReceipt(receiptScope, request.requestKey), [receiptScope, request.requestKey]);
  useEffect(() => () => current.current?.abort(), []);

  async function check(action: 'submit' | 'receipt' | { taskId: string }) {
    const submit = action === 'submit';
    if (
      current.current ||
      (submit && (stalePreview || acceptance === 'uncertain')) ||
      (action === 'receipt' && !receiptScope)
    )
      return;
    const controller = new AbortController();
    current.current = controller;
    setBusy(true);
    setError('');
    if (submit) {
      setSubmissionStarted(true);
      rememberReceipt(receiptScope, request.requestKey, true);
    }
    if (action === 'receipt') setAcceptance('uncertain');
    try {
      let status: CommandTaskStatus;
      if (action === 'submit') {
        status = (
          await submitCommand(
            request.key,
            request.payload,
            request.requestKey,
            request.version,
            controller.signal,
            preview?.destinationStamp,
          )
        ).data;
      } else if (action === 'receipt') {
        const receipt = await findGamePlayerCommandReceipt(request.requestKey, controller.signal);
        if (controller.signal.aborted) return;
        if (!receipt) {
          setAcceptance('missing');
          return;
        }
        status = await getCommandTaskStatus(receipt.taskId, controller.signal);
        if (parseCommandId(status?.idText ?? status?.id) !== receipt.taskId)
          throw new Error('命令受理回执与任务不匹配');
      } else {
        status = await getCommandTaskStatus(action.taskId, controller.signal);
      }
      if (controller.signal.aborted) return;
      if (!status?.status) throw new Error('未取得命令受理回执');
      setTask(status);
      if ((submit || action === 'receipt') && parseCommandId(status.idText ?? status.id)) {
        setAcceptance(undefined);
        rememberReceipt(receiptScope, request.requestKey, false);
      }
    } catch (failure) {
      if (controller.signal.aborted) return;
      if (submit && receiptScope) {
        const status = (failure as ApiError | null)?.status;
        if (acceptance || status === undefined || status === 408 || status >= 500) setAcceptance('uncertain');
        else rememberReceipt(receiptScope, request.requestKey, false);
      }
      setError(failure instanceof Error ? failure.message : '命令状态暂不可用');
    } finally {
      current.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  return (
    <section className="panel dynamic-component" aria-label={`${request.name}的命令确认`}>
      <h3>{request.name}</h3>
      {busy && <p role="status">{!preview ? '正在生成命令预览…' : '正在查询命令结果…'}</p>}
      {error && <p role="alert">{error}</p>}
      {stalePreview && <p role="status">操作目标已变更，请重新预览</p>}
      {acceptance === 'missing' && (
        <p role="status">
          {task ? '暂未查到可用任务编号，请稍后再次核对。' : '暂未查到受理记录。可以稍后核对，或重试原申请。'}
        </p>
      )}
      {task ? (
        <>
          <p role="status">
            {taskId ? `任务 #${taskId}` : '任务编号不可用'} · {commandStatusLabel(task.status)}
          </p>
          <div className="toolbar">
            {taskId && (
              <button type="button" className="outline" disabled={busy} onClick={() => void check({ taskId })}>
                刷新任务状态
              </button>
            )}
            {!taskId && receiptScope && (
              <button type="button" className="outline" disabled={busy} onClick={() => void check('receipt')}>
                核对受理结果
              </button>
            )}
            <Link to={taskId ? `/commands?task=${taskId}` : '/commands'}>命令中心</Link>
            <button type="button" className="outline" disabled={busy} onClick={onClose}>
              关闭
            </button>
          </div>
        </>
      ) : (
        <>
          {preview && (
            <>
              <p>
                {preview.targetCount} 个目标 · {preview.riskLevel} 风险{preview.approvalRequired ? ' · 需要审批' : ''}
              </p>
              {[...preview.errors, ...preview.warnings].map((message, index) => (
                <p key={index}>{message}</p>
              ))}
            </>
          )}
          <div className="toolbar">
            {acceptance && receiptScope && (
              <button type="button" className="outline" disabled={busy} onClick={() => void check('receipt')}>
                核对受理结果
              </button>
            )}
            {preview?.valid && acceptance !== 'uncertain' && (
              <button
                type="button"
                className="primary"
                disabled={busy || stalePreview}
                onClick={() => void check('submit')}
              >
                {acceptance === 'missing'
                  ? '重试原申请'
                  : submissionStarted
                    ? '重试提交'
                    : preview.approvalRequired
                      ? '确认并申请审批'
                      : '确认提交'}
              </button>
            )}
            <button type="button" className="outline" disabled={busy && !!preview} onClick={onClose}>
              {submissionStarted ? '关闭' : '取消'}
            </button>
          </div>
        </>
      )}
    </section>
  );
}
