import { useState } from 'react';
import { createDimension } from '../api';
import type { ProjectDimension } from '../types';
import { InputField, StatusMessage } from '../components/Primitives';

export function DimensionManager({ gameId, onSaved }: { gameId: number; onSaved: () => void }) {
  const [kind, setKind] = useState<ProjectDimension['kind']>('REGION');
  const [name, setName] = useState('');
  const [key, setKey] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [error, setError] = useState('');
  const submit = async () => {
    setBusy(true);
    setError('');
    setMessage('');
    try {
      await createDimension({ gameId, kind, name, key });
      setName('');
      setKey('');
      setMessage('已添加，范围选择器已更新。');
      onSaved();
    } catch (error) {
      setError(error instanceof Error ? error.message : '保存失败');
    } finally {
      setBusy(false);
    }
  };
  return (
    <details className="dp-history">
      <summary>管理当前游戏的地区与渠道</summary>
      <p className="dp-help">仅添加业务实际使用的维度。不分地区或渠道的游戏可跳过。</p>
      <form
        onSubmit={(event) => {
          event.preventDefault();
          void submit();
        }}
      >
        <div className="dp-form-grid">
          <InputField label="维度类型">
            <select value={kind} onChange={(event) => setKind(event.target.value as ProjectDimension['kind'])}>
              <option value="REGION">地区</option>
              <option value="CHANNEL">渠道</option>
            </select>
          </InputField>
          <InputField label="显示名称">
            <input
              required
              maxLength={120}
              value={name}
              onChange={(event) => setName(event.target.value)}
              placeholder="例如：亚洲区、Steam"
            />
          </InputField>
          <InputField label="业务标识" hint="应与实际数据中的标识一致。">
            <input
              required
              pattern="[a-zA-Z0-9_-]{1,80}"
              value={key}
              onChange={(event) => setKey(event.target.value)}
              placeholder="asia / steam"
            />
          </InputField>
        </div>
        <StatusMessage error={error} />
        <button className="primary" disabled={busy} type="submit">
          添加维度
        </button>
        {message && <p role="status">{message}</p>}
      </form>
    </details>
  );
}
