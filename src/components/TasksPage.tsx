import { useCallback, useEffect, useState } from 'react';
import { RefreshCw, RotateCcw, X } from 'lucide-react';
import { getTask, listTasks, retryTask, type OperationTask } from '../operations/tasksApi';
import { Permission } from './Permission';
import { useNotice } from '../notifications';

type Props = { PageTitle: React.ComponentType<{ title: string; desc: string; action?: React.ReactNode }> };
const labels: Record<string, string> = {
  PENDING: '等待中',
  RUNNING: '执行中',
  SUCCESS: '成功',
  COMPLETED: '已完成',
  FAILED: '失败',
  PARTIAL_FAILED: '部分失败',
};
const statusClass = (status: string) =>
  status === 'FAILED' || status === 'PARTIAL_FAILED'
    ? 'danger'
    : status === 'SUCCESS' || status === 'COMPLETED'
      ? 'success'
      : status === 'RUNNING'
        ? 'warning'
        : 'neutral';
const formatDate = (value?: string) => (value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—');

export function TasksPage({ PageTitle }: Props) {
  const [status, setStatus] = useState('');
  const [tasks, setTasks] = useState<OperationTask[]>([]);
  const [selected, setSelected] = useState<OperationTask | null>(null);
  const [loading, setLoading] = useState(true);
  const [retrying, setRetrying] = useState<number | string | null>(null);
  const notice = useNotice();

  const load = useCallback(
    async (quiet = false) => {
      if (!quiet) setLoading(true);
      try {
        const rows = await listTasks(status);
        setTasks(rows);
        if (selected) {
          const current = rows.find((task) => String(task.id) === String(selected.id));
          if (current) setSelected(current);
        }
      } catch (e: any) {
        notice.error(e, '任务加载失败');
      } finally {
        if (!quiet) setLoading(false);
      }
    },
    [status, selected],
  );

  useEffect(() => {
    load();
  }, [status]);
  useEffect(() => {
    const hasActive = tasks.some((task) => task.status === 'RUNNING' || task.status === 'PENDING');
    if (!hasActive) return;
    const timer = window.setInterval(() => load(true), 5000);
    return () => window.clearInterval(timer);
  }, [tasks, load]);

  const openDetail = async (task: OperationTask) => {
    setSelected(task);
    try {
      setSelected(await getTask(task.id));
    } catch (e: any) {
      notice.error(e, '详情加载失败');
    }
  };
  const retry = async (task: OperationTask) => {
    setRetrying(task.id);
    try {
      const updated = await retryTask(task.id);
      setTasks((rows) => rows.map((row) => (String(row.id) === String(task.id) ? updated : row)));
      setSelected(updated);
      notice.success('任务已重新提交');
    } catch (e: any) {
      notice.error(e, '重试失败');
    } finally {
      setRetrying(null);
    }
  };

  return (
    <>
      <PageTitle
        title="任务中心"
        desc="查看操作任务进度、结果并处理失败任务"
        action={
          <button className="outline" onClick={() => load()} disabled={loading}>
            <RefreshCw size={16} />
            刷新
          </button>
        }
      />
      <div className="panel table-panel">
        <div className="toolbar">
          <select aria-label="任务状态筛选" value={status} onChange={(e) => setStatus(e.target.value)}>
            <option value="">全部状态</option>
            {Object.entries(labels).map(([key, label]) => (
              <option key={key} value={key}>
                {label}
              </option>
            ))}
          </select>
          <span className="muted" style={{ margin: 'auto 0 auto 4px' }}>
            共 {tasks.length} 条
          </span>
        </div>
        <div className="table-scroll">
          {loading ? (
            <p className="muted" style={{ padding: 20 }}>
              正在加载任务…
            </p>
          ) : !tasks.length ? (
            <p className="muted" style={{ padding: 20 }}>
              暂无任务
            </p>
          ) : (
            <table>
              <thead>
                <tr>
                  <th>ID</th>
                  <th>操作类型</th>
                  <th>状态</th>
                  <th>操作人</th>
                  <th>目标数</th>
                  <th>创建时间</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {tasks.map((task) => (
                  <tr key={task.id}>
                    <td>#{task.id}</td>
                    <td>{task.operationKind}</td>
                    <td>
                      <span className={'badge ' + statusClass(task.status)}>{labels[task.status] || task.status}</span>
                    </td>
                    <td>{task.operatorName || '—'}</td>
                    <td>{task.targetCount ?? 0}</td>
                    <td>{formatDate(task.createdAt)}</td>
                    <td>
                      <button className="icon-btn" onClick={() => openDetail(task)}>
                        查看详情
                      </button>
                      {(task.status === 'FAILED' || task.status === 'PARTIAL_FAILED') && (
                        <Permission permission="command:submit">
                          <button
                            className="icon-btn danger-text"
                            disabled={retrying === task.id}
                            onClick={() => retry(task)}
                          >
                            <RotateCcw size={13} /> {retrying === task.id ? '重试中' : '重试'}
                          </button>
                        </Permission>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      </div>
      {selected && (
        <div className="drawer task-detail">
          <button
            className="icon-btn"
            style={{ float: 'right' }}
            onClick={() => setSelected(null)}
            aria-label="关闭详情"
          >
            <X size={18} />
          </button>
          <h2>任务详情 #{selected.id}</h2>
          <div className="detail">
            <div>
              <span>操作类型</span>
              <b>{selected.operationKind}</b>
            </div>
            <div>
              <span>状态</span>
              <b>
                <span className={'badge ' + statusClass(selected.status)}>
                  {labels[selected.status] || selected.status}
                </span>
              </b>
            </div>
            <div>
              <span>操作人</span>
              <b>{selected.operatorName || '—'}</b>
            </div>
            <div>
              <span>创建时间</span>
              <b>{formatDate(selected.createdAt)}</b>
            </div>
            <div>
              <span>更新时间</span>
              <b>{formatDate(selected.updatedAt)}</b>
            </div>
            <div>
              <span>结果</span>
              <b>{selected.resultMessage || '—'}</b>
            </div>
          </div>
          {selected.requestPayload && (
            <>
              <h3>请求参数</h3>
              <pre className="json-preview">{selected.requestPayload}</pre>
            </>
          )}
          {(selected.status === 'FAILED' || selected.status === 'PARTIAL_FAILED') && (
            <Permission permission="command:submit">
              <button className="primary" disabled={retrying === selected.id} onClick={() => retry(selected)}>
                <RotateCcw size={15} />
                重试任务
              </button>
            </Permission>
          )}
        </div>
      )}
    </>
  );
}
