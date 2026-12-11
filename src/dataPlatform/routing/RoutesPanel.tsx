import { useState } from 'react';
import { GitBranch, Pencil, Plus, Trash2 } from 'lucide-react';
import { useNotice } from '../../notifications';
import { deleteRoute, saveRoute } from '../api';
import { emptyScope, type Binding, type Dataset, type Route, type ScopeOptions } from '../types';
import { EmptyState, InputField, StatusMessage } from '../components/Primitives';
import { ScopeEditor, scopeSummary } from './ScopeControls';
import { RoutePreview } from './RoutePreview';

export function RoutesPanel({
  dataset,
  bindings,
  routes,
  options,
  refresh,
}: {
  dataset: Dataset;
  bindings: Binding[];
  routes: Route[];
  options: ScopeOptions;
  refresh: () => void;
}) {
  const [editing, setEditing] = useState<Route | 'new' | null>(null);
  const notice = useNotice();
  const remove = async (route: Route) => {
    if (!window.confirm(`删除路由「${route.name}」？相关范围可能暂时无法查询。`)) return;
    try {
      await deleteRoute(route);
      refresh();
    } catch (error) {
      notice.error(error);
    }
  };
  return (
    <section>
      <div className="dp-section-head">
        <div>
          <h3>
            <GitBranch size={18} /> 数据路由
          </h3>
          <p>按实际部署选择来源。相同优先级下，明确的子范围覆盖父范围。</p>
        </div>
        <button className="primary" disabled={!bindings.length} onClick={() => setEditing('new')}>
          <Plus size={15} />
          新增路由
        </button>
      </div>
      {!bindings.length && (
        <EmptyState title="先建立数据映射">在连接中浏览数据对象，选择字段并映射到这个数据集。</EmptyState>
      )}
      {editing && (
        <RouteEditor
          key={editing === 'new' ? 'new' : `${editing.id}:${editing.version}`}
          dataset={dataset}
          bindings={bindings}
          options={options}
          editing={editing === 'new' ? undefined : editing}
          onSaved={() => {
            setEditing(null);
            refresh();
          }}
          onClose={() => setEditing(null)}
        />
      )}
      <div className="dp-route-list">
        {routes.map((route) => (
          <article key={route.id}>
            <div>
              <b>{route.name}</b>
              <span className={`dp-badge ${route.enabled ? 'success' : ''}`}>{route.enabled ? '已启用' : '草稿'}</span>
              <p>{scopeSummary(route.scope, options)}</p>
              <small>
                来源：{bindings.find((binding) => binding.id === route.bindingId)?.name || '绑定已失效'} · 优先级{' '}
                {route.priority}
              </small>
            </div>
            <button onClick={() => setEditing(route)} aria-label={`编辑路由 ${route.name}`}>
              <Pencil size={16} />
            </button>
            <button onClick={() => void remove(route)} aria-label={`删除路由 ${route.name}`}>
              <Trash2 size={16} />
            </button>
          </article>
        ))}
      </div>
      {!!routes.length && (
        <RoutePreview
          dataset={dataset}
          options={options}
          revision={routes.map((route) => `${route.id}:${route.version}`).join(',')}
        />
      )}
    </section>
  );
}

function RouteEditor({
  dataset,
  bindings,
  options,
  editing,
  onSaved,
  onClose,
}: {
  dataset: Dataset;
  bindings: Binding[];
  options: ScopeOptions;
  editing?: Route;
  onSaved: () => void;
  onClose: () => void;
}) {
  const [form, setForm] = useState<Omit<Route, 'id'>>(
    () =>
      editing || {
        datasetId: dataset.id,
        bindingId: bindings[0]?.id || 0,
        name: '',
        scope: emptyScope(),
        priority: 100,
        enabled: true,
        version: 0,
      },
  );
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const patch = (value: Partial<typeof form>) => setForm((current) => ({ ...current, ...value }));
  const submit = async () => {
    setBusy(true);
    setError('');
    try {
      await saveRoute(form, editing?.id);
      onSaved();
    } catch (error) {
      setError(error instanceof Error ? error.message : '保存失败');
    } finally {
      setBusy(false);
    }
  };
  return (
    <form
      className="dp-mapping"
      onSubmit={(event) => {
        event.preventDefault();
        void submit();
      }}
    >
      <RouteTargetFields form={form} bindings={bindings} patch={patch} />
      <ScopeEditor value={form.scope} options={options} onChange={(scope) => patch({ scope })} />
      <div className="dp-form-grid">
        <InputField label="优先级" hint="数值越小越优先。范围冲突时服务端会拒绝启用。">
          <input
            required
            type="number"
            min={0}
            max={10000}
            value={form.priority}
            onChange={(event) => patch({ priority: Number(event.target.value) })}
          />
        </InputField>
        <label className="dp-check">
          <input
            type="checkbox"
            checked={form.enabled}
            onChange={(event) => patch({ enabled: event.target.checked })}
          />
          保存后启用
        </label>
      </div>
      <StatusMessage error={error} />
      <div className="dp-actions">
        <button className="primary" type="submit" disabled={busy}>
          {busy ? '校验中…' : '校验并保存路由'}
        </button>
        <button type="button" onClick={onClose}>
          取消
        </button>
      </div>
    </form>
  );
}

function RouteTargetFields({
  form,
  bindings,
  patch,
}: {
  form: Omit<Route, 'id'>;
  bindings: Binding[];
  patch: (value: Partial<Route>) => void;
}) {
  return (
    <div className="dp-form-grid">
      <InputField label="路由名称">
        <input
          required
          maxLength={120}
          value={form.name}
          onChange={(event) => patch({ name: event.target.value })}
          placeholder="例如：默认玩家来源"
        />
      </InputField>
      <InputField label="目标数据映射">
        <select required value={form.bindingId} onChange={(event) => patch({ bindingId: Number(event.target.value) })}>
          {bindings
            .filter((item) => item.enabled)
            .map((item) => (
              <option key={item.id} value={item.id}>
                {item.name}
              </option>
            ))}
        </select>
      </InputField>
    </div>
  );
}
