import { useEffect, useId, useRef, useState } from 'react';
import { readGameCharacter, type GameCharacter } from '../playerApi';
import { useScope } from '../scope';
import type { PageField } from '../pageSchema';

export function PagePlayerPicker({
  field,
  value,
  disabled,
  preview,
  onChange,
}: {
  field: PageField;
  value: string;
  disabled: boolean;
  preview: boolean;
  onChange: (characterId: string) => void;
}) {
  const input = useId();
  const { gameId, environmentId } = useScope();
  const [draft, setDraft] = useState(value);
  const [result, setResult] = useState<GameCharacter>();
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const request = useRef<AbortController | undefined>(undefined);
  const available = gameId != null && environmentId != null;
  useEffect(() => () => request.current?.abort(), []);

  async function search() {
    const id = draft.trim();
    if (disabled || preview || !available || !id || request.current) return;
    const controller = new AbortController();
    request.current = controller;
    if (value) onChange('');
    setLoading(true);
    setError('');
    setResult(undefined);
    try {
      const character = await readGameCharacter(id, controller.signal);
      if (!controller.signal.aborted) setResult(character);
    } catch (failure) {
      if (!controller.signal.aborted) setError((failure as Error).message || '角色查询失败');
    } finally {
      if (!controller.signal.aborted) {
        request.current = undefined;
        setLoading(false);
      }
    }
  }

  function edit(id: string) {
    request.current?.abort();
    request.current = undefined;
    setLoading(false);
    setDraft(id);
    setResult(undefined);
    setError('');
    if (value) onChange('');
  }

  const unavailable = disabled || preview || !available;
  return (
    <div className="field-card">
      <label htmlFor={input}>{field.label}</label>
      <div className="toolbar">
        <input
          id={input}
          type="search"
          placeholder="游戏内角色 ID"
          maxLength={100}
          value={draft}
          disabled={unavailable}
          onChange={(event) => edit(event.target.value)}
          onKeyDown={(event) => {
            if (event.key !== 'Enter') return;
            event.preventDefault();
            void search();
          }}
        />
        <button
          className="outline"
          type="button"
          disabled={unavailable || loading || !draft.trim()}
          onClick={() => void search()}
        >
          {loading ? '正在查询角色…' : '查询角色'}
        </button>
      </div>
      {!preview && !available && <p className="muted">请选择游戏和环境。</p>}
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      {result?.found === false && <p role="status">未找到该角色</p>}
      {value ? (
        <div className="toolbar">
          <span role="status">已选择 {result?.name || value}</span>
          <button className="outline" type="button" disabled={unavailable} onClick={() => edit('')}>
            清除选择
          </button>
        </div>
      ) : (
        result?.found && (
          <button type="button" className="outline" disabled={unavailable} onClick={() => onChange(result.characterId)}>
            选择 {result.name || result.characterId}
          </button>
        )
      )}
    </div>
  );
}
