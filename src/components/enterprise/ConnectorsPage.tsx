import { useState } from 'react';
import { QueryPage as Layout } from '../index';
import { Permission } from '../Permission';
import { resourceRequest, useResourceList } from './useResourceList';

type Connector = {
  id: number;
  bindingKey: string;
  connectorKey: string;
  endpointUrl?: string;
  protocol: string;
  healthStatus: string;
};
type Binding = { bindingKey: string; connectorKey: string; endpointUrl: string; protocol: string };
const initial: Binding = { bindingKey: '', connectorKey: '', endpointUrl: '', protocol: 'HTTP' };

export function ConnectorsPage() {
  const connectors = useResourceList<Connector>('/api/connectors');
  const [form, setForm] = useState(initial);
  const save = async () => {
    if (await connectors.act(() => resourceRequest('/api/connectors', 'POST', form), '连接器配置已保存'))
      setForm(initial);
  };
  return (
    <Layout title="连接器" description="管理连接器绑定与服务健康状态">
      <Permission permission="connector:manage">
        <BindingEditor form={form} setForm={setForm} save={save} busy={connectors.busy} />
      </Permission>
      <section className="panel">
        <div className="panel-head">
          <h3>连接器列表</h3>
          <button disabled={connectors.busy} onClick={connectors.reload}>
            刷新
          </button>
        </div>
        <table>
          <thead>
            <tr>
              <th>绑定标识</th>
              <th>连接器</th>
              <th>协议</th>
              <th>健康状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {connectors.items.map((item) => (
              <tr key={item.id}>
                <td>{item.bindingKey}</td>
                <td>{item.connectorKey}</td>
                <td>{item.protocol}</td>
                <td>{item.healthStatus}</td>
                <td>
                  <Permission permission="connector:manage">
                    <button
                      disabled={connectors.busy}
                      onClick={() =>
                        setForm({
                          bindingKey: item.bindingKey,
                          connectorKey: item.connectorKey,
                          endpointUrl: item.endpointUrl ?? '',
                          protocol: item.protocol,
                        })
                      }
                    >
                      编辑
                    </button>
                    <button
                      disabled={connectors.busy}
                      onClick={() =>
                        connectors.act(
                          () => resourceRequest(`/api/connectors/${item.id}/health`, 'POST'),
                          '健康检查已完成',
                        )
                      }
                    >
                      检查健康
                    </button>
                  </Permission>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {!connectors.busy && !connectors.items.length && <p className="muted">暂无连接器</p>}
      </section>
    </Layout>
  );
}

function BindingEditor({
  form,
  setForm,
  save,
  busy,
}: {
  form: Binding;
  setForm: (value: Binding) => void;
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
      <h3>连接器配置</h3>
      <label>
        绑定标识
        <input
          required
          value={form.bindingKey}
          pattern="[a-z0-9][a-z0-9._-]*"
          onChange={(event) => setForm({ ...form, bindingKey: event.target.value })}
        />
      </label>
      <label>
        连接器标识
        <input
          required
          value={form.connectorKey}
          pattern="[a-z0-9][a-z0-9._-]*"
          onChange={(event) => setForm({ ...form, connectorKey: event.target.value })}
        />
      </label>
      <label>
        服务地址
        <input
          required
          type="url"
          value={form.endpointUrl}
          onChange={(event) => setForm({ ...form, endpointUrl: event.target.value })}
        />
      </label>
      <p className="muted">服务地址必须符合已配置的远程访问白名单。</p>
      <button disabled={busy} type="submit">
        保存连接器
      </button>
      <button type="button" className="outline" onClick={() => setForm(initial)}>
        重置
      </button>
    </form>
  );
}
