import { useCallback, useState } from 'react';
import { ShieldCheck, Trash2 } from 'lucide-react';
import { apiClient } from '../../apiClient';
import { useNotice } from '../../notifications';
import { createGrant, listGrants, revokeGrant } from '../api';
import { emptyScope, type Dataset, type Grant, type ScopeOptions } from '../types';
import { useRemote } from '../useRemote';
import { InputField, StatusMessage } from '../components/Primitives';
import { ScopeEditor, scopeSummary } from './ScopeControls';

export function GrantsPanel({ dataset, options }: { dataset: Dataset; options: ScopeOptions }) {
  const remote = useRemote(useCallback(() => listGrants(dataset.id), [dataset.id]));
  const [form, setForm] = useState<Omit<Grant, 'id'>>({
    datasetId: dataset.id,
    subjectType: 'ROLE',
    subject: 'OPERATOR',
    scope: emptyScope(),
  });
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const notice = useNotice();
  const submit = async () => {
    setBusy(true);
    setError('');
    try {
      await createGrant(form);
      remote.refresh();
      notice.success('数据集访问授权已保存');
    } catch (error) {
      setError(error instanceof Error ? error.message : '保存失败');
    } finally {
      setBusy(false);
    }
  };
  const revoke = async (grant: Grant) => {
    if (!window.confirm(`撤销 ${grant.subject} 的这条授权？`)) return;
    try {
      await revokeGrant(grant.id);
      remote.refresh();
    } catch (error) {
      notice.error(error);
    }
  };
  return (
    <section className="dp-grants">
      <h3>
        <ShieldCheck size={18} /> 读取授权
      </h3>
      <p className="dp-help">管理员可管理数据。其他成员需要角色或团队授权，同时满足平台的查询权限。</p>
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      {remote.value?.map((grant) => (
        <div className="dp-grant-row" key={grant.id}>
          <div>
            <b>
              {grant.subjectType} · {grant.subject}
            </b>
            <p>{scopeSummary(grant.scope, options)}</p>
          </div>
          <button onClick={() => void revoke(grant)} aria-label={`撤销授权 ${grant.subject}`}>
            <Trash2 size={16} />
          </button>
        </div>
      ))}
      <details className="dp-history">
        <summary>添加访问授权</summary>
        <form
          onSubmit={(event) => {
            event.preventDefault();
            void submit();
          }}
        >
          <div className="dp-form-grid">
            <InputField label="授权对象类型">
              <select
                value={form.subjectType}
                onChange={(event) =>
                  setForm({ ...form, subjectType: event.target.value as Grant['subjectType'], subject: '' })
                }
              >
                <option value="ROLE">角色</option>
                <option value="TEAM">团队</option>
                <option value="USER">用户</option>
              </select>
            </InputField>
            <GrantSubject
              type={form.subjectType}
              value={form.subject}
              onChange={(subject) => setForm({ ...form, subject })}
            />
          </div>
          <ScopeEditor value={form.scope} options={options} onChange={(scope) => setForm({ ...form, scope })} />
          <StatusMessage error={error} />
          <button className="primary" disabled={busy} type="submit">
            保存授权
          </button>
        </form>
      </details>
    </section>
  );
}

function GrantSubject({
  type,
  value,
  onChange,
}: {
  type: Grant['subjectType'];
  value: string;
  onChange: (value: string) => void;
}) {
  if (type === 'ROLE')
    return (
      <InputField label="角色">
        <select required value={value} onChange={(event) => onChange(event.target.value)}>
          <option value="">请选择角色</option>
          <option value="OPERATOR">运营人员</option>
          <option value="VIEWER">只读人员</option>
          <option value="APPROVER">审批人员</option>
        </select>
      </InputField>
    );
  if (type === 'TEAM') return <TeamSubject value={value} onChange={onChange} />;
  return (
    <InputField label="用户名">
      <input
        required
        value={value}
        onChange={(event) => onChange(event.target.value)}
        placeholder="已有平台成员的用户名"
      />
    </InputField>
  );
}

function TeamSubject({ value, onChange }: { value: string; onChange: (value: string) => void }) {
  const load = useCallback(async () => {
    const response = await apiClient<{ data: { id: number; name: string }[] }>('/api/admin/platform/teams');
    return response.data;
  }, []);
  const remote = useRemote(load);
  return (
    <InputField label="团队">
      <select required value={value} onChange={(event) => onChange(event.target.value)}>
        <option value="">请选择团队</option>
        {remote.value?.map((item) => (
          <option key={item.id} value={item.id}>
            {item.name}
          </option>
        ))}
      </select>
      <StatusMessage error={remote.error} retry={remote.refresh} />
    </InputField>
  );
}
