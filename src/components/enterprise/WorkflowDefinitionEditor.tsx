import { useRef, useState, type FormEvent } from 'react';
import { useNotice } from '../../notifications';
import { resourceRequest, useResourceList } from './useResourceList';
import { workflowValue, type ScalarType, type WorkflowValueType } from './workflowInputs';
import { approvalSettings, EMPTY_APPROVAL, type WorkflowApprovalDraft } from './workflowApproval';
import { WorkflowApprovalFields } from './WorkflowApprovalFields';

const nodeLabels = {
  START: '开始',
  CONDITION: '条件',
  APPROVAL: '人工审批',
  COMMAND: '受控命令',
  END: '结束',
};
type NodeType = keyof typeof nodeLabels;
type CommandDefinition = {
  id: number;
  commandKey: string;
  name: string;
  version: number;
  status: string;
  executorKind: string;
};

type NodeDraft = WorkflowApprovalDraft & {
  id: number;
  key: string;
  type: NodeType;
  next: string;
  whenFalse: string;
  field: string;
  operator: 'EQ' | 'NE' | 'EXISTS';
  valueType: ScalarType;
  value: string;
  commandId: number | null;
  inputs: { name: string; source: string }[];
};

const makeNode = (id: number, type: NodeType, key = `step-${id}`, next = ''): NodeDraft => ({
  id,
  key,
  type,
  next,
  whenFalse: '',
  field: '',
  operator: 'EQ',
  valueType: 'TEXT',
  value: '',
  ...EMPTY_APPROVAL,
  commandId: null,
  inputs: [],
});
const initialNodes = () => [
  makeNode(1, 'START', 'start', 'review'),
  makeNode(2, 'APPROVAL', 'review', 'end'),
  makeNode(3, 'END', 'end'),
];

function serializeNode(node: NodeDraft, commands: CommandDefinition[]) {
  const identity = { key: node.key, type: node.type };
  if (node.type === 'END') return identity;
  if (node.type === 'CONDITION') {
    const condition = { field: node.field, operator: node.operator };
    return {
      ...identity,
      next: { true: node.next, false: node.whenFalse },
      condition:
        node.operator === 'EXISTS' ? condition : { ...condition, value: workflowValue(node.valueType, node.value) },
    };
  }
  if (node.type === 'APPROVAL') return { ...identity, next: node.next, ...approvalSettings(node) };
  if (node.type === 'COMMAND') {
    const command = commands.find((item) => item.id === node.commandId);
    if (!command) throw new Error('请选择已发布的受控命令');
    const inputs = Object.fromEntries(node.inputs.map(({ name, source }) => [name.trim(), source.trim()]));
    if (Object.keys(inputs).length !== node.inputs.length) throw new Error('命令输入字段不能重复');
    return { ...identity, next: node.next, commandKey: command.commandKey, commandVersion: command.version, inputs };
  }
  return { ...identity, next: node.next };
}

export function WorkflowDefinitionEditor({
  commandRead,
  reload,
}: {
  commandRead: boolean;
  reload: () => Promise<void>;
}) {
  const [open, setOpen] = useState(false);
  return (
    <>
      <button type="button" className="outline" aria-expanded={open} onClick={() => setOpen(!open)}>
        {open ? '关闭发布表单' : '发布流程版本'}
      </button>
      {open &&
        (commandRead ? (
          <PublicationWithCommands reload={reload} />
        ) : (
          <PublicationForm commandRead={false} commands={[]} reload={reload} />
        ))}
    </>
  );
}

function PublicationWithCommands({ reload }: { reload: () => Promise<void> }) {
  const commandList = useResourceList<CommandDefinition>('/api/commands/definitions');
  const commands = commandList.items.filter(
    (item) => item.status === 'PUBLISHED' && ['REMOTE', 'ZONE_STATUS', 'PLAYER_STATUS'].includes(item.executorKind),
  );
  return <PublicationForm commandRead commands={commands} reload={reload} />;
}

function PublicationForm({
  commandRead,
  commands,
  reload,
}: {
  commandRead: boolean;
  commands: CommandDefinition[];
  reload: () => Promise<void>;
}) {
  const [key, setKey] = useState('');
  const [version, setVersion] = useState(1);
  const [deadline, setDeadline] = useState('');
  const [nodes, setNodes] = useState(initialNodes);
  const [busy, setBusy] = useState(false);
  const pending = useRef(false);
  const notice = useNotice();

  const update = (id: number, changes: Partial<NodeDraft>) =>
    setNodes((previous) => previous.map((node) => (node.id === id ? { ...node, ...changes } : node)));
  const publish = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (pending.current) return;
    pending.current = true;
    setBusy(true);
    try {
      const params = new URLSearchParams({ key: key.trim(), version: String(version) });
      await resourceRequest(`/api/workflows/definitions?${params}`, 'POST', {
        runtime: 'GRAPH',
        ...(deadline ? { deadlineSeconds: Number(deadline) } : {}),
        nodes: nodes.map((node) => serializeNode(node, commands)),
      });
      notice.success('流程版本已发布');
      await reload();
    } catch (error) {
      notice.error(error, '流程发布失败');
    } finally {
      pending.current = false;
      setBusy(false);
    }
  };

  return (
    <form className="config-form workflow-form" onSubmit={publish}>
      <fieldset disabled={busy}>
        <div className="inline-fields">
          <label>
            流程标识
            <input required pattern="[a-z0-9][a-z0-9.\-]{0,99}" value={key} onChange={(e) => setKey(e.target.value)} />
          </label>
          <label>
            版本
            <input
              type="number"
              required
              min={1}
              value={version}
              onChange={(e) => setVersion(Number(e.target.value))}
            />
          </label>
          <label>
            时限（秒）
            <input type="number" min={1} max={2592000} value={deadline} onChange={(e) => setDeadline(e.target.value)} />
          </label>
        </div>
        {nodes.map((node) => (
          <fieldset key={node.id} className="field-card">
            <legend>
              {nodeLabels[node.type]} · {node.key}
            </legend>
            <NodeFields
              node={node}
              nodes={nodes}
              commands={commands}
              commandRead={commandRead}
              change={(fields) => update(node.id, fields)}
            />
            {node.type !== 'START' && nodes.length > 2 && (
              <button
                type="button"
                className="outline"
                onClick={() => setNodes((previous) => previous.filter((item) => item.id !== node.id))}
              >
                移除节点
              </button>
            )}
          </fieldset>
        ))}
        <div className="op-actions">
          <button
            type="button"
            className="outline"
            disabled={nodes.length >= 64}
            onClick={() =>
              setNodes((previous) => [
                ...previous,
                makeNode(Math.max(...previous.map((node) => node.id)) + 1, 'APPROVAL'),
              ])
            }
          >
            新增节点
          </button>
          <button type="submit" className="primary">
            发布版本
          </button>
        </div>
      </fieldset>
    </form>
  );
}

function NodeFields({
  node,
  nodes,
  commands,
  commandRead,
  change,
}: {
  node: NodeDraft;
  nodes: NodeDraft[];
  commands: CommandDefinition[];
  commandRead: boolean;
  change: (fields: Partial<NodeDraft>) => void;
}) {
  const targets = nodes.filter((item) => item.id !== node.id && item.type !== 'START');
  return (
    <>
      <div className="inline-fields">
        <label>
          节点标识
          <input required value={node.key} onChange={(e) => change({ key: e.target.value })} />
        </label>
        <label>
          节点类型
          <select
            value={node.type}
            disabled={node.type === 'START'}
            onChange={(e) => change({ type: e.target.value as NodeType })}
          >
            {(Object.keys(nodeLabels) as NodeType[])
              .filter((type) => (type !== 'START' || node.type === 'START') && (type !== 'COMMAND' || commandRead))
              .map((type) => (
                <option key={type} value={type}>
                  {nodeLabels[type]}
                </option>
              ))}
          </select>
        </label>
        {node.type !== 'END' && (
          <Successor
            label={node.type === 'CONDITION' ? '条件成立时' : '后继节点'}
            options={targets}
            value={node.next}
            change={(next) => change({ next })}
          />
        )}
        {node.type === 'CONDITION' && (
          <Successor
            label="条件不成立时"
            options={targets}
            value={node.whenFalse}
            change={(whenFalse) => change({ whenFalse })}
          />
        )}
      </div>
      {node.type === 'CONDITION' && <ConditionFields node={node} change={change} />}
      {node.type === 'APPROVAL' && <WorkflowApprovalFields value={node} change={change} />}
      {node.type === 'COMMAND' && <CommandFields node={node} commands={commands} change={change} />}
    </>
  );
}

function Successor({
  label,
  options,
  value,
  change,
}: {
  label: string;
  options: NodeDraft[];
  value: string;
  change: (value: string) => void;
}) {
  return (
    <label>
      {label}
      <select required value={value} onChange={(e) => change(e.target.value)}>
        <option value="">选择节点</option>
        {options.map((node) => (
          <option key={node.id} value={node.key}>
            {node.key}
          </option>
        ))}
      </select>
    </label>
  );
}

function ConditionFields({ node, change }: { node: NodeDraft; change: (fields: Partial<NodeDraft>) => void }) {
  return (
    <div className="inline-fields">
      <label>
        输入字段
        <input required value={node.field} onChange={(e) => change({ field: e.target.value })} />
      </label>
      <label>
        比较方式
        <select value={node.operator} onChange={(e) => change({ operator: e.target.value as NodeDraft['operator'] })}>
          <option value="EQ">等于</option>
          <option value="NE">不等于</option>
          <option value="EXISTS">存在</option>
        </select>
      </label>
      {node.operator !== 'EXISTS' && (
        <WorkflowValueFields
          label="比较值"
          type={node.valueType}
          value={node.value}
          changeType={(valueType) => change({ valueType: valueType as ScalarType, value: '' })}
          changeValue={(value) => change({ value })}
        />
      )}
    </div>
  );
}

function CommandFields({
  node,
  commands,
  change,
}: {
  node: NodeDraft;
  commands: CommandDefinition[];
  change: (fields: Partial<NodeDraft>) => void;
}) {
  return (
    <>
      <label>
        已发布命令
        <select
          required
          value={node.commandId ?? ''}
          onChange={(e) => change({ commandId: Number(e.target.value) || null })}
        >
          <option value="">选择命令版本</option>
          {commands.map((command) => (
            <option value={command.id} key={command.id}>
              {command.name} · v{command.version}
            </option>
          ))}
        </select>
      </label>
      {node.inputs.map((input, index) => (
        <div className="inline-fields" key={index}>
          <label>
            命令字段
            <input
              required
              value={input.name}
              onChange={(e) =>
                change({
                  inputs: node.inputs.map((item, i) => (i === index ? { ...item, name: e.target.value } : item)),
                })
              }
            />
          </label>
          <label>
            提交输入字段
            <input
              required
              value={input.source}
              onChange={(e) =>
                change({
                  inputs: node.inputs.map((item, i) => (i === index ? { ...item, source: e.target.value } : item)),
                })
              }
            />
          </label>
          <button
            type="button"
            className="outline"
            onClick={() => change({ inputs: node.inputs.filter((_, i) => i !== index) })}
          >
            移除映射
          </button>
        </div>
      ))}
      <button
        type="button"
        className="outline"
        disabled={node.inputs.length >= 64}
        onClick={() => change({ inputs: [...node.inputs, { name: '', source: '' }] })}
      >
        添加输入映射
      </button>
    </>
  );
}

export function WorkflowValueFields({
  label,
  type,
  value,
  allowStructure = false,
  changeType,
  changeValue,
}: {
  label: string;
  type: WorkflowValueType;
  value: string;
  allowStructure?: boolean;
  changeType: (type: WorkflowValueType) => void;
  changeValue: (value: string) => void;
}) {
  return (
    <>
      <label>
        {label}类型
        <select value={type} onChange={(e) => changeType(e.target.value as WorkflowValueType)}>
          <option value="TEXT">文本</option>
          <option value="NUMBER">数字</option>
          <option value="BOOLEAN">布尔</option>
          <option value="NULL">空值</option>
          {allowStructure && <option value="STRUCTURE">数组或对象</option>}
        </select>
      </label>
      {type === 'BOOLEAN' ? (
        <label>
          {label}
          <select value={value || 'false'} onChange={(e) => changeValue(e.target.value)}>
            <option value="false">否</option>
            <option value="true">是</option>
          </select>
        </label>
      ) : type === 'STRUCTURE' ? (
        <label>
          {label}
          <textarea required value={value} onChange={(e) => changeValue(e.target.value)} />
        </label>
      ) : (
        type !== 'NULL' && (
          <label>
            {label}
            <input
              type={type === 'NUMBER' ? 'number' : 'text'}
              step="any"
              value={value}
              onChange={(e) => changeValue(e.target.value)}
            />
          </label>
        )
      )}
    </>
  );
}
