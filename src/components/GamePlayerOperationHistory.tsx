import { useCallback, useState } from 'react';
import { Link } from 'react-router-dom';
import { StatusMessage } from '../dataPlatform/components/Primitives';
import { gamePlayerOperationHistory } from '../playerApi';
import { commandStatusLabel } from './PageCommandConfirmation';
import { useLatestRead } from './useLatestRead';

const operationLabels: Record<string, string> = {
  PLAYER_STATUS: '封禁与解禁',
  PLAYER_CHAT: '禁言与解除',
  PLAYER_KICK: '踢下线',
  PLAYER_ITEM_GRANT: '物品发放',
};
const failureLabels: Record<string, string> = {
  PERMANENT: '确定失败',
  RETRYABLE: '可重试故障',
  UNKNOWN: '远端结果待核对',
};

const operationStatuses = [
  'PENDING_APPROVAL',
  'QUEUED',
  'RUNNING',
  'MANUAL_REVIEW',
  'SUCCEEDED',
  'PARTIAL_FAILED',
  'FAILED',
  'CANCELLED',
];

export function GamePlayerOperationHistory({ characterId }: { characterId: string }) {
  const [cursors, setCursors] = useState<string[]>([]);
  const [kind, setKind] = useState('');
  const [status, setStatus] = useState('');
  const beforeId = cursors[cursors.length - 1];
  const history = useLatestRead(
    useCallback(
      (signal) => gamePlayerOperationHistory(characterId, { beforeId, kind, status }, signal),
      [beforeId, characterId, kind, status],
    ),
  );
  const next = history.value?.nextBeforeId;
  const items = history.value?.items;
  return (
    <section className="panel table-panel" aria-label="角色操作记录">
      <div className="toolbar">
        <h3>角色操作记录</h3>
        <button type="button" className="outline" disabled={history.busy} onClick={history.refresh}>
          刷新操作记录
        </button>
      </div>
      <div className="toolbar game-player-history-filters">
        <label>
          <span>操作类型</span>
          <select
            value={kind}
            onChange={(event) => {
              setKind(event.target.value);
              setCursors([]);
            }}
          >
            <option value="">全部操作</option>
            {Object.entries(operationLabels).map(([value, label]) => (
              <option key={value} value={value}>
                {label}
              </option>
            ))}
          </select>
        </label>
        <label>
          <span>任务状态</span>
          <select
            value={status}
            onChange={(event) => {
              setStatus(event.target.value);
              setCursors([]);
            }}
          >
            <option value="">全部状态</option>
            {operationStatuses.map((value) => (
              <option key={value} value={value}>
                {commandStatusLabel(value)}
              </option>
            ))}
          </select>
        </label>
      </div>
      <StatusMessage busy={history.busy} error={history.error} retry={history.refresh} />
      {items?.length ? (
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>申请时间</th>
                <th>操作</th>
                <th>状态</th>
                <th>失败反馈</th>
                <th>命令任务</th>
              </tr>
            </thead>
            <tbody>
              {items.map((item) => (
                <tr key={item.taskId}>
                  <td>{new Date(item.createdAt).toLocaleString()}</td>
                  <td>{operationLabels[item.kind] ?? item.kind}</td>
                  <td>{commandStatusLabel(item.status)}</td>
                  <td>
                    {item.failureClass ? (failureLabels[item.failureClass] ?? item.failureClass) : '—'}
                    {item.failedItems > 0 && ` · ${item.failedItems} 项`}
                  </td>
                  <td>
                    <Link to={`/commands?task=${item.taskId}`}>
                      {item.status === 'PENDING_APPROVAL' ? '查看待审任务' : '查看任务'} #{item.taskId}
                    </Link>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : (
        items && <p role="status">{kind || status ? '没有符合筛选条件的操作记录' : '当前角色暂无此页操作记录'}</p>
      )}
      <div className="toolbar">
        <button
          type="button"
          className="outline"
          disabled={!beforeId || history.busy}
          onClick={() => setCursors((values) => values.slice(0, -1))}
        >
          上一页操作记录
        </button>
        <button
          type="button"
          className="outline"
          disabled={!next || history.busy}
          onClick={() => next && setCursors((values) => [...values, next])}
        >
          下一页操作记录
        </button>
      </div>
    </section>
  );
}
