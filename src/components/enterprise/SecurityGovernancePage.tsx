import { useState } from 'react';
import { QueryPage as Layout } from '../index';
import { Permission } from '../Permission';
import { resourceRequest, useResourceList } from './useResourceList';
import { MfaEnrollmentPanel } from './MfaEnrollmentPanel';
import { OidcLinksPanel } from './OidcLinksPanel';

type FieldPolicy = {
  id?: number;
  resourceKind: string;
  fieldName: string;
  classification: string;
  masked: boolean;
  maskPattern: string;
  exportPermission?: string;
};
const initial: FieldPolicy = {
  resourceKind: '',
  fieldName: '',
  classification: 'PII',
  masked: true,
  maskPattern: 'FULL',
  exportPermission: '',
};

export function SecurityGovernancePage() {
  const policies = useResourceList<FieldPolicy>('/api/security/fields');
  const [form, setForm] = useState(initial);
  const save = async () => {
    if (await policies.act(() => resourceRequest('/api/security/fields', 'PUT', form), '字段策略已保存'))
      setForm(initial);
  };
  return (
    <Layout title="安全治理" description="配置字段分类、脱敏方式和导出权限">
      <Permission permission="mfa:manage">
        <MfaEnrollmentPanel />
      </Permission>
      <Permission permission="sso:manage">
        <OidcLinksPanel />
      </Permission>
      <Permission permission="field:policy">
        <PolicyEditor form={form} setForm={setForm} save={save} busy={policies.busy} />
      </Permission>
      <section className="panel">
        <div className="panel-head">
          <h3>字段策略</h3>
          <button disabled={policies.busy} onClick={policies.reload}>
            刷新
          </button>
        </div>
        <table>
          <thead>
            <tr>
              <th>资源</th>
              <th>字段</th>
              <th>分类</th>
              <th>脱敏</th>
              <th>导出权限</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {policies.items.map((policy) => (
              <tr key={policy.id}>
                <td>{policy.resourceKind}</td>
                <td>{policy.fieldName}</td>
                <td>{policy.classification}</td>
                <td>{policy.masked ? policy.maskPattern : '未脱敏'}</td>
                <td>{policy.exportPermission || '未单独限制'}</td>
                <td>
                  <Permission permission="field:policy">
                    <button onClick={() => setForm(policy)}>编辑</button>
                  </Permission>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {!policies.busy && !policies.items.length && <p className="muted">暂无字段策略</p>}
      </section>
    </Layout>
  );
}

function PolicyEditor({
  form,
  setForm,
  save,
  busy,
}: {
  form: FieldPolicy;
  setForm: (value: FieldPolicy) => void;
  save: () => Promise<void>;
  busy: boolean;
}) {
  return (
    <form
      className="panel"
      onSubmit={(event) => {
        event.preventDefault();
        void save();
      }}
    >
      <h3>字段策略配置</h3>
      <PolicyFieldIdentity form={form} setForm={setForm} />
      <label>
        数据分类
        <select
          value={form.classification}
          onChange={(event) => setForm({ ...form, classification: event.target.value })}
        >
          {['PUBLIC', 'INTERNAL', 'PII', 'FINANCIAL', 'SECRET'].map((value) => (
            <option key={value}>{value}</option>
          ))}
        </select>
      </label>
      <label>
        <input
          type="checkbox"
          checked={form.masked}
          onChange={(event) => setForm({ ...form, masked: event.target.checked })}
        />
        默认脱敏
      </label>
      <label>
        脱敏方式
        <select
          value={form.maskPattern ?? 'FULL'}
          onChange={(event) => setForm({ ...form, maskPattern: event.target.value })}
        >
          <option value="FULL">全部隐藏</option>
          <option value="ACCOUNT">账号</option>
          <option value="EMAIL">邮箱</option>
          <option value="PHONE">电话</option>
          <option value="GENERIC">保留首尾</option>
        </select>
      </label>
      <label>
        导出所需权限
        <input
          value={form.exportPermission ?? ''}
          onChange={(event) => setForm({ ...form, exportPermission: event.target.value })}
          placeholder="players:export"
        />
      </label>
      <button type="submit" disabled={busy}>
        保存字段策略
      </button>
      <button type="button" className="outline" onClick={() => setForm(initial)}>
        重置
      </button>
    </form>
  );
}

function PolicyFieldIdentity({ form, setForm }: { form: FieldPolicy; setForm: (value: FieldPolicy) => void }) {
  return (
    <>
      <label>
        资源标识
        <input
          required
          value={form.resourceKind}
          onChange={(event) => setForm({ ...form, resourceKind: event.target.value })}
          placeholder="players"
        />
      </label>
      <label>
        字段名称
        <input
          required
          value={form.fieldName}
          onChange={(event) => setForm({ ...form, fieldName: event.target.value })}
          placeholder="accountId"
        />
      </label>
    </>
  );
}
