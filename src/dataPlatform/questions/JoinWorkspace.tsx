import { useState } from 'react';
import { GitMerge, Plus, X } from 'lucide-react';
import { useScope } from '../../scope';
import { EmptyState, InputField, StatusMessage } from '../components/Primitives';
import { JoinInputPicker } from './JoinInputPicker';
import type { JoinResult, JoinType } from './joinApi';
import type { Question } from './types';
import { useJoinRun } from './useJoinRun';
import './join-workspace.css';

type KeyPair = { left: string; right: string };
const emptyPair = (): KeyPair => ({ left: '', right: '' });

export function JoinWorkspace() {
  const { gameId, environmentId } = useScope();
  if (!gameId) return <EmptyState title="选择要查询的游戏">关联查询使用当前游戏的已保存查询。</EmptyState>;
  return <GameJoinWorkspace key={`${gameId}:${environmentId}`} gameId={gameId} />;
}

function GameJoinWorkspace({ gameId }: { gameId: number }) {
  const [left, setLeft] = useState<Question>();
  const [right, setRight] = useState<Question>();
  const [keys, setKeys] = useState<KeyPair[]>([emptyPair()]);
  const [joinType, setJoinType] = useState<JoinType>('INNER');
  const [outputLimit, setOutputLimit] = useState(200);
  const execution = useJoinRun();
  const ready =
    left &&
    right &&
    left.id !== right.id &&
    keys.every((key) => key.left && key.right) &&
    Number.isInteger(outputLimit) &&
    outputLimit >= 1 &&
    outputLimit <= 200;

  function select(side: keyof KeyPair, query: Question | undefined) {
    (side === 'left' ? setLeft : setRight)(query);
    setKeys((current) => current.map((key) => ({ ...key, [side]: '' })));
    execution.clear();
  }

  return (
    <section className="dp-workspace dq-join">
      <div className="dp-section-head">
        <h2>关联查询</h2>
      </div>
      <div className="dp-form-grid">
        <JoinInputPicker
          label="左侧查询"
          gameId={gameId}
          value={left}
          disabled={execution.busy}
          onSelect={(query) => select('left', query)}
        />
        <JoinInputPicker
          label="右侧查询"
          gameId={gameId}
          value={right}
          disabled={execution.busy}
          onSelect={(query) => select('right', query)}
        />
      </div>
      <form
        onSubmit={(event) => {
          event.preventDefault();
          if (!ready || execution.busy) return;
          void execution.run({
            joinType,
            outputLimit,
            left: { questionId: left.id, questionVersion: left.version, keyFields: keys.map((key) => key.left) },
            right: { questionId: right.id, questionVersion: right.version, keyFields: keys.map((key) => key.right) },
          });
        }}
      >
        <fieldset className="dq-join-settings" disabled={execution.busy}>
          <JoinKeys
            pairs={keys}
            leftFields={left?.definition.fields ?? []}
            rightFields={right?.definition.fields ?? []}
            onChange={(next) => {
              setKeys(next);
              execution.clear();
            }}
          />
          <JoinOptions
            joinType={joinType}
            outputLimit={outputLimit}
            onTypeChange={(next) => {
              setJoinType(next);
              execution.clear();
            }}
            onLimitChange={(next) => {
              setOutputLimit(next);
              execution.clear();
            }}
          />
        </fieldset>
        <div className="dp-actions">
          <button type="submit" className="primary" disabled={!ready || execution.busy}>
            <GitMerge size={16} />
            执行关联
          </button>
          {execution.busy && (
            <button type="button" disabled={execution.cancelState !== 'idle'} onClick={() => void execution.cancel()}>
              <X size={16} />
              {execution.cancelState === 'accepted' ? '正在取消…' : '取消关联'}
            </button>
          )}
          {execution.busy && <span role="status">正在关联…</span>}
        </div>
      </form>
      <StatusMessage error={execution.error} />
      {execution.result && <JoinResults result={execution.result} />}
    </section>
  );
}

function JoinOptions({
  joinType,
  outputLimit,
  onTypeChange,
  onLimitChange,
}: {
  joinType: JoinType;
  outputLimit: number;
  onTypeChange: (type: JoinType) => void;
  onLimitChange: (limit: number) => void;
}) {
  return (
    <div className="dp-form-grid dq-join-options">
      <InputField label="关联方式">
        <select value={joinType} onChange={(event) => onTypeChange(event.target.value === 'LEFT' ? 'LEFT' : 'INNER')}>
          <option value="INNER">仅匹配行</option>
          <option value="LEFT">保留左侧全部行</option>
        </select>
      </InputField>
      <InputField label="结果行上限" hint="超过上限时停止关联，请缩小查询范围。">
        <input
          type="number"
          value={outputLimit || ''}
          min={1}
          max={200}
          onChange={(event) => onLimitChange(Number(event.target.value))}
        />
      </InputField>
    </div>
  );
}

function JoinKeys({
  pairs,
  leftFields,
  rightFields,
  onChange,
}: {
  pairs: KeyPair[];
  leftFields: string[];
  rightFields: string[];
  onChange: (next: KeyPair[]) => void;
}) {
  function select(index: number, side: keyof KeyPair, value: string) {
    onChange(pairs.map((pair, position) => (position === index ? { ...pair, [side]: value } : pair)));
  }

  return (
    <div className="dq-join-keys">
      {pairs.map((pair, index) => (
        <div className="dq-join-key" key={index}>
          {(['left', 'right'] as const).map((side) => {
            const fields = side === 'left' ? leftFields : rightFields;
            return (
              <InputField key={side} label={`${side === 'left' ? '左侧' : '右侧'}关联键 ${index + 1}`}>
                <select
                  value={pair[side]}
                  disabled={!fields.length}
                  onChange={(event) => select(index, side, event.target.value)}
                >
                  <option value="">选择字段</option>
                  {fields.map((field) => (
                    <option
                      key={field}
                      value={field}
                      disabled={pairs.some((other, position) => position !== index && other[side] === field)}
                    >
                      {field}
                    </option>
                  ))}
                </select>
              </InputField>
            );
          })}
          {pairs.length > 1 && (
            <button
              type="button"
              aria-label={`移除关联键 ${index + 1}`}
              onClick={() => onChange(pairs.filter((_, position) => position !== index))}
            >
              <X size={16} />
            </button>
          )}
        </div>
      ))}
      {pairs.length < 3 && (
        <button
          type="button"
          disabled={pairs.length >= Math.min(leftFields.length, rightFields.length)}
          onClick={() => onChange([...pairs, emptyPair()])}
        >
          <Plus size={16} />
          增加关联键
        </button>
      )}
    </div>
  );
}

function JoinResults({ result }: { result: JoinResult }) {
  return (
    <section className="dp-results" aria-label="关联结果">
      <div className="dp-result-caption" role="status">
        <b>关联结果</b>
        <span>{result.rows.length} 行</span>
      </div>
      <div className="dp-table-scroll">
        <table>
          <thead>
            <tr>
              {result.columns.map((column) => (
                <th key={column} scope="col">
                  {column}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {result.rows.map((row, index) => (
              <tr key={index}>
                {result.columns.map((column) => {
                  const value = row[column];
                  const text = value == null ? '—' : typeof value === 'object' ? JSON.stringify(value) : String(value);
                  return (
                    <td key={column} title={text}>
                      {text}
                    </td>
                  );
                })}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  );
}
