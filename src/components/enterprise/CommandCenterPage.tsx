import { useCallback, useEffect, useState } from 'react';
import { Link, useLocation, useSearchParams } from 'react-router-dom';
import { hasPermission, useAuth } from '../../auth';
import { parseCommandId } from '../../commandId';
import { StatusMessage } from '../../dataPlatform/components/Primitives';
import {
  decideCommand,
  getCommandTaskStatus,
  listCommandDefinitions,
  listCommandTasks,
  type CommandTaskAction,
  type CommandTaskStatus,
} from '../../enterpriseApi';
import { useScope } from '../../scope';
import {
  gamePlayerReceiptIdentity,
  itemGrantReceiptScope,
  playerCommandReceiptScope,
  receiptNavigationFor,
  rememberReceipt,
  type GamePlayerReceiptNavigation,
} from '../gamePlayerReceiptStorage';
import { QueryPage as Layout } from '../index';
import { commandStatusLabel } from '../PageCommandConfirmation';
import { useLatestRead } from '../useLatestRead';
import { CommandReviewAttachments } from './CommandReviewAttachments';
import { ItemGrantBatchReview } from './ItemGrantBatchReview';
import './command-center.css';

const impactLabels: Record<string, string> = {
  status: '目标状态',
  expectedState: '申请前状态',
  expectedLoginOpen: '申请前登录状态',
  loginOpen: '目标登录状态',
  reason: '申请理由',
  characterId: '角色 ID',
  itemId: '物品 ID',
  quantity: '发放数量',
};

function taskParams(params: URLSearchParams, id?: string) {
  const next = new URLSearchParams(params);
  if (id) next.set('task', id);
  else next.delete('task');
  return next;
}

export function CommandCenterPage() {
  const { gameId, environmentId } = useScope();
  const { user } = useAuth();
  const { state } = useLocation();
  const [params] = useSearchParams();
  const identity = gamePlayerReceiptIdentity(user, gameId, environmentId);
  const batchId = parseCommandId(params.get('itemGrantBatch'));
  if (batchId) {
    const receipt = receiptNavigationFor(state, identity && itemGrantReceiptScope(...identity), batchId);
    return (
      <ItemGrantBatchReview
        key={`${user?.tenantId}:${user?.username}:${gameId}:${environmentId}:${batchId}`}
        id={batchId}
        receipt={receipt}
      />
    );
  }
  const receipt = receiptNavigationFor(
    state,
    identity && playerCommandReceiptScope(...identity),
    parseCommandId(params.get('task')),
  );
  return <CommandCenter key={`${gameId}:${environmentId}`} receipt={receipt} />;
}

function CommandCenter({ receipt }: { receipt?: GamePlayerReceiptNavigation }) {
  const { user } = useAuth();
  const [params, setParams] = useSearchParams();
  const taskId = parseCommandId(params.get('task'));
  const operationId = params.get('operationId') || '';
  const [draft, setDraft] = useState<{ filter: string; value: string }>();
  const input = draft?.filter === operationId ? draft.value : operationId;
  const [status, setStatus] = useState('');
  const [revision, setRevision] = useState(0);
  const list = useLatestRead(
    useCallback(
      (signal) => Promise.all([listCommandDefinitions(signal), listCommandTasks({ status, operationId }, signal)]),
      [status, operationId],
    ),
  );
  const [definitions, tasks] = list.value ?? [[], []];
  const [taskDetail, setTaskDetail] = useState<{ id: string; value?: CommandTaskStatus; error?: string }>();
  const detail = taskDetail?.id === taskId ? taskDetail?.value : undefined;
  const detailError = taskDetail?.id === taskId ? taskDetail?.error : undefined;
  const refresh = () => {
    list.refresh();
    setTaskDetail((value) => (value?.error ? undefined : value));
    setRevision((value) => value + 1);
  };

  function applyOperationId(value: string) {
    setDraft(undefined);
    if (value === operationId) {
      refresh();
      return;
    }
    setTaskDetail(undefined);
    const next = taskParams(params);
    if (value) next.set('operationId', value);
    else next.delete('operationId');
    setParams(next);
  }

  useEffect(() => {
    if (!taskId) return;
    const controller = new AbortController();
    getCommandTaskStatus(taskId, controller.signal)
      .then((task) => {
        if (controller.signal.aborted) return;
        if (receipt && (!task?.status || parseCommandId(task.idText ?? task.id) !== taskId))
          throw new Error('受理回执与任务详情不匹配');
        setTaskDetail({ id: taskId, value: task });
        if (receipt) rememberReceipt(receipt.scope, receipt.requestKey, false);
      })
      .catch((failure: Error) => {
        if (!controller.signal.aborted) setTaskDetail({ id: taskId, error: failure.message });
      });
    return () => controller.abort();
  }, [taskId, revision, receipt]);

  return (
    <Layout title="命令中心" description="核阅申请、裁决并查看远端执行结果">
      <section className="panel table-panel" aria-label="命令任务">
        <form
          className="toolbar"
          onSubmit={(event) => {
            event.preventDefault();
            if (input.trim()) applyOperationId(input.trim());
          }}
        >
          <label>
            状态{' '}
            <select
              value={status}
              onChange={(event) => {
                setStatus(event.target.value);
                refresh();
              }}
            >
              <option value="">全部</option>
              {[
                'PENDING_APPROVAL',
                'QUEUED',
                'RUNNING',
                'SUCCEEDED',
                'FAILED',
                'PARTIAL_FAILED',
                'CANCELLED',
                'MANUAL_REVIEW',
              ].map((value) => (
                <option key={value} value={value}>
                  {commandStatusLabel(value)}
                </option>
              ))}
            </select>
          </label>
          <label className="search command-operation-search">
            <input
              type="search"
              aria-label="操作 ID"
              placeholder="输入完整操作 ID"
              maxLength={200}
              value={input}
              onChange={(event) => setDraft({ filter: operationId, value: event.target.value })}
            />
          </label>
          <button type="submit" className="primary" disabled={!input.trim()}>
            查找操作
          </button>
          {operationId && (
            <button type="button" className="outline" onClick={() => applyOperationId('')}>
              清除操作 ID
            </button>
          )}
          <button type="button" className="outline" onClick={refresh} disabled={list.busy}>
            刷新任务
          </button>
        </form>
        <StatusMessage busy={list.busy} error={list.error} retry={refresh} />
        {!list.busy && !list.error && !tasks.length && (
          <p className="pagination" role="status">
            {operationId ? '没有符合条件的命令任务' : '暂无命令任务'}
          </p>
        )}
        {tasks.length > 0 && (
          <div className="table-scroll">
            <table>
              <thead>
                <tr>
                  <th>任务</th>
                  <th>命令</th>
                  <th>申请人</th>
                  <th>状态</th>
                  <th>失败项</th>
                </tr>
              </thead>
              <tbody>
                {tasks.map((task, index) => {
                  const id = parseCommandId(task.idText ?? task.id);
                  return (
                    <tr key={id ?? task.operationId ?? index}>
                      <td>
                        {id ? <Link to={{ search: taskParams(params, id).toString() }}>#{id}</Link> : '编号不可用'}
                      </td>
                      <td>
                        {definitions.find((definition) => definition.commandKey === task.commandKey)?.name ??
                          task.commandKey}
                      </td>
                      <td>{task.operatorName ?? '—'}</td>
                      <td>{commandStatusLabel(task.status)}</td>
                      <td>{task.failedItems ?? 0}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </section>
      {taskId && <StatusMessage busy={!detailError && !detail} error={detailError} retry={refresh} />}
      {taskId && detail && !detailError && (
        <CommandReview
          key={taskId}
          taskId={taskId}
          task={detail}
          revision={revision}
          canReview={!!user && hasPermission(user, 'command:approve') && user.username !== detail.operatorName}
          canCancel={!!user && hasPermission(user, 'command:submit') && user.username === detail.operatorName}
          onChange={(task) => {
            setTaskDetail({ id: taskId, value: task });
            refresh();
          }}
          onClose={() => {
            setTaskDetail(undefined);
            setParams(taskParams(params));
          }}
        />
      )}
      {definitions.length > 0 && (
        <details className="panel">
          <summary>命令定义</summary>
          <div className="table-scroll">
            <table>
              <thead>
                <tr>
                  <th>命令</th>
                  <th>风险</th>
                  <th>执行器</th>
                  <th>版本</th>
                  <th>状态</th>
                </tr>
              </thead>
              <tbody>
                {definitions.map((definition) => (
                  <tr key={definition.id}>
                    <td>
                      {definition.name} <code>{definition.commandKey}</code>
                    </td>
                    <td>{definition.riskLevel}</td>
                    <td>{definition.executorKind}</td>
                    <td>{definition.version}</td>
                    <td>{definition.status}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </details>
      )}
    </Layout>
  );
}

function CommandReview({
  taskId,
  task,
  revision,
  canReview,
  canCancel,
  onChange,
  onClose,
}: {
  taskId: string;
  task: CommandTaskStatus;
  revision: number;
  canReview: boolean;
  canCancel: boolean;
  onChange: (task: CommandTaskStatus) => void;
  onClose: () => void;
}) {
  const [reason, setReason] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [outcome, setOutcome] = useState('');
  async function decide(action: CommandTaskAction) {
    setBusy(true);
    setError('');
    try {
      const updated = await decideCommand(taskId, action, reason.trim() || undefined);
      setOutcome(`当前状态 ${commandStatusLabel(updated.status)}`);
      onChange(updated);
    } catch (failure) {
      setError((failure as Error).message);
    } finally {
      setBusy(false);
    }
  }
  const pending = task.status === 'PENDING_APPROVAL';
  const review = pending && canReview;
  const cancel = (pending || task.status === 'QUEUED') && canCancel;
  const reconcile = canReview && task.canReconcilePlayerStatus;
  const reconcileGrant = canReview && task.canReconcileItemGrant;
  const batchId = parseCommandId(task.itemGrantBatchIdText ?? task.itemGrantBatchId);
  return (
    <section className="panel detail" aria-label={`命令任务 ${taskId}`}>
      <h3>命令任务 #{taskId}</h3>
      {batchId && <Link to={`/commands?itemGrantBatch=${batchId}`}>发奖批次 #{batchId}</Link>}
      {(
        [
          ['命令', task.commandKey],
          ['定义版本', task.commandVersion],
          ['申请人', task.operatorName],
          ['操作 ID', task.operationId],
          ['游戏 ID', task.gameId],
          ['环境 ID', task.environmentId],
          ['区服 ID', task.zoneId],
          ['目标数', task.targetCount],
          ['状态', commandStatusLabel(task.status)],
          ['执行结果', task.resultMessage],
          ['裁决说明', task.reviewReason],
        ] as const
      )
        .filter(([, value]) => value != null)
        .map(([label, value]) => (
          <div key={label}>
            <span>{label}</span>
            <b>{value}</b>
          </div>
        ))}
      {Object.entries(task.impact ?? {}).map(([key, value]) => (
        <div key={key}>
          <span>{impactLabels[key] || key}</span>
          <b>
            {(key === 'expectedLoginOpen' || key === 'loginOpen') && typeof value === 'boolean'
              ? value
                ? '开放'
                : '关闭'
              : String(value)}
          </b>
        </div>
      ))}
      <CommandReviewAttachments key={`${revision}:${task.status}`} id={taskId} pending={pending} />
      {outcome && <p role="status">{outcome}</p>}
      {error && <p role="alert">{error}</p>}
      {(review || cancel) && (
        <label>
          处理说明 <textarea value={reason} maxLength={500} onChange={(event) => setReason(event.target.value)} />
        </label>
      )}
      <div className="toolbar">
        {review && (
          <>
            <button type="button" className="primary" disabled={busy} onClick={() => void decide('approve')}>
              通过申请
            </button>
            <button type="button" className="danger" disabled={busy} onClick={() => void decide('reject')}>
              拒绝申请
            </button>
          </>
        )}
        {cancel && (
          <button type="button" className="outline" disabled={busy} onClick={() => void decide('cancel')}>
            撤回申请
          </button>
        )}
        {reconcile && (
          <button
            type="button"
            className="primary"
            disabled={busy}
            onClick={() => void decide('reconcile-player-status')}
          >
            核对游戏回执
          </button>
        )}
        {reconcileGrant && (
          <button type="button" className="outline" disabled={busy} onClick={() => void decide('reconcile-item-grant')}>
            核对发奖回执
          </button>
        )}
        <button type="button" className="outline" disabled={busy} onClick={onClose}>
          关闭详情
        </button>
      </div>
    </section>
  );
}
