import { Link } from 'react-router-dom';
import { Permission } from '../Permission';
import { useResourceList } from './useResourceList';

type Task = {
  id: number;
  nodeKey: string;
  nodeType?: string;
  approvalsRequired: number;
  approvalsReceived: number;
  status: string;
  commandTaskId?: number;
  approversJson?: string;
  assigneeTeamId?: number;
  escalateAfterSeconds?: number;
  escalateToRole?: string;
  escalatedAt?: string;
};

function assigned(task: Task) {
  try {
    const names: unknown = JSON.parse(task.approversJson ?? '[]');
    if (!Array.isArray(names) || names.some((name: unknown) => typeof name !== 'string'))
      return '审批人配置当前不可显示';
    return names.length ? names.join('、') : task.assigneeTeamId ? '由指派团队处理' : '当前有权审批者';
  } catch {
    return '审批人配置当前不可显示';
  }
}

export function WorkflowTasksPanel({ id, graph, close }: { id: number; graph: boolean; close: () => void }) {
  const tasks = useResourceList<Task>(`/api/workflows/${id}/tasks`);
  return (
    <section className="panel workflow-task-list">
      <div className="panel-head">
        <h3>实例 {id} 的任务</h3>
        <div className="op-actions">
          <button disabled={tasks.busy} onClick={() => void tasks.reload()}>
            刷新任务
          </button>
          <button onClick={close}>关闭</button>
        </div>
      </div>
      {tasks.items.map((task) => (
        <article className="field-card" key={task.id}>
          <p>
            {task.nodeKey} · {task.status}
            {(!task.nodeType || ['APPROVAL', 'ACTION'].includes(task.nodeType)) &&
              ` · ${task.approvalsReceived}/${task.approvalsRequired}`}
            {task.commandTaskId && (
              <Permission permission="command:read">
                {' · '}
                <Link to={`/commands?task=${task.commandTaskId}`}>查看命令任务</Link>
              </Permission>
            )}
          </p>
          {['APPROVAL', 'ACTION'].includes(task.nodeType ?? '') && (
            <>
              <p className="muted">
                初始审批人：{assigned(task)}
                {task.assigneeTeamId ? ` · 团队 ${task.assigneeTeamId}` : ''}
              </p>
              {Boolean(task.escalateAfterSeconds && task.escalateToRole) && (
                <p className="muted">
                  {graph
                    ? `升级策略：激活后 ${task.escalateAfterSeconds} 秒 → 角色 ${task.escalateToRole}`
                    : '此流程按历史审批方式处理，升级策略未启用'}
                  {task.escalatedAt && ` · 已升级 ${new Date(task.escalatedAt).toLocaleString('zh-CN')}`}
                </p>
              )}
            </>
          )}
        </article>
      ))}
      {!tasks.busy && !tasks.items.length && <p className="muted">暂无人工任务</p>}
    </section>
  );
}
