import { useRef, useState, type FormEvent } from 'react';
import { apiClient } from '../../apiClient';
import { useNotice } from '../../notifications';
import { WorkflowValueFields } from './WorkflowDefinitionEditor';
import { workflowValue, type WorkflowValueType } from './workflowInputs';

export type WorkflowPublishedDefinition = {
  id: number;
  workflowKey: string;
  version: number;
  status: string;
  definitionJson?: string;
};

type Input = { name: string; enabled: boolean; type: WorkflowValueType; value: string };

function inputFields(definition: WorkflowPublishedDefinition) {
  const fields = new Set<string>();
  const graph = JSON.parse(definition.definitionJson ?? '{}') as {
    nodes?: { condition?: { field: string }; inputs?: Record<string, string> }[];
  };
  for (const node of graph.nodes ?? []) {
    if (node.condition?.field) fields.add(node.condition.field);
    for (const field of Object.values(node.inputs ?? {})) fields.add(field);
  }
  return [...fields].sort().map((name): Input => ({ name, enabled: true, type: 'TEXT', value: '' }));
}

export function WorkflowStartForm({
  definition,
  close,
  reload,
}: {
  definition: WorkflowPublishedDefinition;
  close: () => void;
  reload: () => Promise<void>;
}) {
  const [inputs, setInputs] = useState(() => inputFields(definition));
  const [businessType, setBusinessType] = useState('');
  const [businessKey, setBusinessKey] = useState('');
  const [busy, setBusy] = useState(false);
  const request = useRef({ signature: '', key: '', pending: false });
  const notice = useNotice();
  const change = (name: string, update: Partial<Input>) =>
    setInputs((previous) => previous.map((input) => (input.name === name ? { ...input, ...update } : input)));

  const start = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (request.current.pending) return;
    request.current.pending = true;
    setBusy(true);
    try {
      const params = new URLSearchParams({
        key: definition.workflowKey,
        version: String(definition.version),
        businessType: businessType.trim(),
      });
      if (businessKey.trim()) params.set('businessKey', businessKey.trim());
      const body = JSON.stringify(
        Object.fromEntries(
          inputs.filter((input) => input.enabled).map(({ name, type, value }) => [name, workflowValue(type, value)]),
        ),
      );
      const signature = `${params}:${body}`;
      if (request.current.signature !== signature) {
        request.current.signature = signature;
        request.current.key = `wf-${crypto.randomUUID()}`;
      }
      await apiClient(`/api/workflows/instances?${params}`, {
        method: 'POST',
        body,
        headers: { 'Idempotency-Key': request.current.key },
      });
      notice.success('工作流已启动');
      await reload();
      close();
    } catch (error) {
      notice.error(error, '工作流启动失败');
    } finally {
      request.current.pending = false;
      setBusy(false);
    }
  };

  return (
    <form className="panel config-form workflow-form" onSubmit={start}>
      <h3>
        启动 {definition.workflowKey} · v{definition.version}
      </h3>
      <fieldset disabled={busy}>
        <div className="inline-fields">
          <label>
            业务类型
            <input required maxLength={80} value={businessType} onChange={(e) => setBusinessType(e.target.value)} />
          </label>
          <label>
            业务引用
            <input maxLength={180} value={businessKey} onChange={(e) => setBusinessKey(e.target.value)} />
          </label>
        </div>
        {inputs.map((input) => (
          <fieldset key={input.name} className="field-card">
            <legend>{input.name}</legend>
            <label className="checkbox-label">
              <input
                type="checkbox"
                checked={input.enabled}
                onChange={(e) => change(input.name, { enabled: e.target.checked })}
              />
              提交此字段
            </label>
            {input.enabled && (
              <div className="inline-fields">
                <WorkflowValueFields
                  label={input.name}
                  allowStructure
                  type={input.type}
                  value={input.value}
                  changeType={(type) => change(input.name, { type, value: '' })}
                  changeValue={(value) => change(input.name, { value })}
                />
              </div>
            )}
          </fieldset>
        ))}
        <div className="op-actions">
          <button type="button" className="outline" onClick={close}>
            关闭启动表单
          </button>
          <button type="submit" className="primary">
            确认启动
          </button>
        </div>
      </fieldset>
    </form>
  );
}
