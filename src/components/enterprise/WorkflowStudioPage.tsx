import { useState } from 'react';
import { QueryPage as Layout } from '../index';
import { Permission } from '../Permission';
import { hasPermission, useAuth } from '../../auth';
import { resourceRequest, useResourceList } from './useResourceList';
import { WorkflowDefinitionEditor } from './WorkflowDefinitionEditor';
import { WorkflowStartForm, type WorkflowPublishedDefinition } from './WorkflowStartForm';
import { WorkflowTasksPanel } from './WorkflowTasksPanel';
import '../../styles.workflow.css';

type Instance = {
  id: number;
  businessType: string;
  businessKey?: string;
  status: string;
  actor: string;
  currentNode?: string;
  definitionVersion: number;
  runtimeMode?: string;
};

export function WorkflowStudioPage() {
  const instances = useResourceList<Instance>('/api/workflows');
  const definitions = useResourceList<WorkflowPublishedDefinition>('/api/workflows/definitions');
  const { user } = useAuth();
  const [selected, setSelected] = useState<number>();
  const [starting, setStarting] = useState<WorkflowPublishedDefinition>();
  return (
    <Layout title="工作流管理" description="发布流程版本、启动实例并跟踪审批及命令任务">
      <section className="panel">
        <div className="panel-head">
          <h3>流程定义</h3>
        </div>
        <Permission permission="workflow:manage">
          <WorkflowDefinitionEditor
            commandRead={Boolean(user && hasPermission(user, 'command:read'))}
            reload={definitions.reload}
          />
        </Permission>
        {definitions.items.map((definition) => (
          <div key={definition.id} className="panel-head">
            <span>
              {definition.workflowKey} · v{definition.version} · {definition.status}
            </span>
            {canStart(definition) && (
              <Permission permission="workflow:execute">
                <button
                  className="outline"
                  onClick={() => setStarting(definition)}
                  aria-label={`启动 ${definition.workflowKey} v${definition.version}`}
                >
                  启动流程
                </button>
              </Permission>
            )}
          </div>
        ))}
        {!definitions.busy && !definitions.items.length && <p className="muted">暂无流程定义</p>}
      </section>
      {starting && (
        <WorkflowStartForm
          key={starting.id}
          definition={starting}
          close={() => setStarting(undefined)}
          reload={instances.reload}
        />
      )}
      <section className="panel">
        <div className="panel-head">
          <h3>运行实例</h3>
          <button disabled={instances.busy} onClick={instances.reload}>
            刷新
          </button>
        </div>
        <div className="workflow-table-scroll">
          <table>
            <thead>
              <tr>
                <th>ID</th>
                <th>业务</th>
                <th>版本</th>
                <th>状态</th>
                <th>当前节点</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {instances.items.map((instance) => (
                <tr key={instance.id}>
                  <td>{instance.id}</td>
                  <td>
                    {instance.businessType} / {instance.businessKey}
                  </td>
                  <td>v{instance.definitionVersion}</td>
                  <td>{instance.status}</td>
                  <td>{instance.currentNode ?? '—'}</td>
                  <td>
                    <button onClick={() => setSelected(instance.id)}>查看任务</button>
                    <WorkflowDecision instance={instance} busy={instances.busy} act={instances.act} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        {!instances.busy && !instances.items.length && <p className="muted">暂无工作流实例</p>}
      </section>
      {selected != null && (
        <WorkflowTasksPanel
          key={selected}
          id={selected}
          graph={instances.items.find((item) => item.id === selected)?.runtimeMode === 'GRAPH'}
          close={() => setSelected(undefined)}
        />
      )}
    </Layout>
  );
}

function canStart(definition: WorkflowPublishedDefinition) {
  if (definition.status !== 'PUBLISHED') return false;
  try {
    return JSON.parse(definition.definitionJson ?? '{}')?.runtime === 'GRAPH';
  } catch {
    return false;
  }
}

function WorkflowDecision({
  instance,
  busy,
  act,
}: {
  instance: Instance;
  busy: boolean;
  act: (action: () => Promise<unknown>, message: string) => Promise<boolean>;
}) {
  const { user } = useAuth();
  const decide = (approve: boolean) => {
    const reason = window.prompt(approve ? '请输入批准理由' : '请输入拒绝理由');
    if (!reason?.trim()) return;
    return act(
      () =>
        resourceRequest(`/api/workflows/${instance.id}/${approve ? 'approve' : 'reject'}`, 'POST', {
          reason,
          nodeKey: instance.currentNode,
        }),
      '审批意见已提交',
    );
  };
  if (
    instance.status !== 'PENDING' ||
    instance.businessType === 'lifecycle-command' ||
    instance.actor === user?.username
  )
    return null;
  return (
    <Permission permission="workflow:approve">
      <button disabled={busy} onClick={() => decide(true)}>
        批准
      </button>
      <button disabled={busy} onClick={() => decide(false)}>
        拒绝
      </button>
    </Permission>
  );
}
