import { useCallback, useState } from 'react';
import { ArrowRight, Save, X } from 'lucide-react';
import { listAdmin } from '../../adminApi';
import { useNotice } from '../../notifications';
import { saveConnection, testConnection } from '../api';
import { CONNECTORS, type Connection, type ConnectionForm, type ConnectionSettings } from '../types';
import { useRemote } from '../useRemote';
import { InputField, StatusMessage } from '../components/Primitives';
import { ConnectorPicker, DatabaseFields } from './ConnectionFields';
import { copyDraft } from './connectionCopy';

const initialSettings: ConnectionSettings = {
  databaseType: 'MYSQL',
  host: '',
  port: 3306,
  databaseName: '',
  username: '',
  authDatabase: '',
  tls: true,
  allowPublicKeyRetrieval: false,
  remoteConnectionId: null,
  timeoutSeconds: 10,
};

export function ConnectionEditor({
  editing,
  copyFrom,
  onSaved,
  onClose,
}: {
  editing?: Connection;
  copyFrom?: Connection;
  onSaved: (item: Connection) => void;
  onClose: () => void;
}) {
  const { form, busy, error, patch, settings, submit } = useConnectionDraft(editing, copyFrom, onSaved);
  const reusePassword = editing?.passwordConfigured && editing.settings.databaseType === form.settings.databaseType;
  return (
    <form
      className="dp-editor"
      onSubmit={(event) => {
        event.preventDefault();
        void submit();
      }}
    >
      <div className="dp-section-head">
        <div>
          <span className="dp-eyebrow">CONNECTION SETUP</span>
          <h2>{copyFrom ? '复制连接' : editing ? '编辑连接' : '接入一个数据源'}</h2>
        </div>
        <button type="button" aria-label="关闭连接编辑" onClick={onClose}>
          <X size={20} />
        </button>
      </div>
      {copyFrom && (
        <p className="dp-copy-hint">已复制「{copyFrom.name}」的非秘密配置；密码不会回显，请重新输入并保存验证。</p>
      )}
      <ConnectorPicker
        value={form.settings.databaseType}
        onChange={(type) => settings({ databaseType: type, port: CONNECTORS[type].port })}
      />
      <InputField label="连接名称">
        <input
          required
          maxLength={100}
          value={form.name}
          onChange={(event) => patch({ name: event.target.value })}
          placeholder="例如：正式环境 · 玩家数据库"
        />
      </InputField>
      {form.settings.databaseType === 'HTTP_JSON' ? (
        <ApiConnectionField
          value={form.settings.remoteConnectionId}
          onChange={(remoteConnectionId) => settings({ remoteConnectionId })}
        />
      ) : (
        <>
          <DatabaseFields value={form.settings} onChange={settings} />
          <InputField
            label={reusePassword ? '替换密码' : '连接密码'}
            hint={reusePassword ? '留空保留已保存密码；原密码不会回显。' : '凭据在服务端加密保存。'}
          >
            <input
              required={!reusePassword}
              type="password"
              autoComplete="new-password"
              value={form.password}
              onChange={(event) => patch({ password: event.target.value })}
            />
          </InputField>
        </>
      )}
      <InputField label="用途说明">
        <input
          maxLength={500}
          value={form.description || ''}
          onChange={(event) => patch({ description: event.target.value })}
          placeholder="这份数据用来做什么，由谁维护"
        />
      </InputField>
      <label className="dp-check">
        <input type="checkbox" checked={form.enabled} onChange={(event) => patch({ enabled: event.target.checked })} />
        启用此连接
      </label>
      <StatusMessage error={error} />
      <div className="dp-actions">
        <button className="primary" disabled={busy} type="submit">
          <Save size={16} />
          {busy ? '正在保存与验证…' : '保存并验证'}
          <ArrowRight size={16} />
        </button>
        <button type="button" disabled={busy} onClick={onClose}>
          取消
        </button>
      </div>
    </form>
  );
}

function ApiConnectionField({ value, onChange }: { value: number | null; onChange: (value: number | null) => void }) {
  const load = useCallback(() => listAdmin('integrations'), []);
  const remote = useRemote(load);
  return (
    <>
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      <InputField label="已登记的游戏 API" hint="在接入管理中配置服务地址与鉴权，然后选择要读取的资源路径。">
        <select required value={value || ''} onChange={(event) => onChange(Number(event.target.value) || null)}>
          <option value="">请选择 API 连接</option>
          {remote.value?.map((item) => (
            <option key={String(item.id)} value={Number(item.id)}>
              {String(item.name)}
            </option>
          ))}
        </select>
      </InputField>
      <a href="/integrations">前往接入管理</a>
    </>
  );
}

function useConnectionDraft(
  editing: Connection | undefined,
  copyFrom: Connection | undefined,
  onSaved: (item: Connection) => void,
) {
  const [form, setForm] = useState<ConnectionForm>(() =>
    editing
      ? { ...editing, password: '' }
      : copyFrom
        ? copyDraft(copyFrom)
        : { name: '', description: '', settings: initialSettings, password: '', enabled: true, version: 0 },
  );
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const notice = useNotice();
  const patch = (value: Partial<ConnectionForm>) => setForm((current) => ({ ...current, ...value }));
  const settings = (value: Partial<ConnectionSettings>) =>
    setForm((current) => ({ ...current, settings: { ...current.settings, ...value } }));
  const submit = async () => {
    setBusy(true);
    setError('');
    try {
      const saved = await saveConnection(form, editing?.id);
      if (saved.enabled) {
        try {
          const result = await testConnection(saved.id);
          if (result.success) notice.success(`连接已保存：${result.message}`);
          else notice.error(new Error(result.message), '已保存，但连接测试失败');
        } catch (error) {
          notice.error(error, '连接已保存，暂时无法完成测试，可在列表重试');
        }
      } else notice.success('连接配置已保存');
      setForm((current) => ({ ...current, password: '' }));
      onSaved(saved);
    } catch (error) {
      setError(error instanceof Error ? error.message : '保存失败');
    } finally {
      setBusy(false);
    }
  };
  return { form, busy, error, patch, settings, submit };
}
