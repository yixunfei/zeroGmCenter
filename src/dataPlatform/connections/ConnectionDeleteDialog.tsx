import { useCallback, useEffect, useRef, useState } from 'react';
import { RefreshCw, ShieldAlert, Trash2, X } from 'lucide-react';
import { connectionReferences, deleteConnection } from '../api';
import type { Connection, ConnectionReferences } from '../types';
import { StatusMessage } from '../components/Primitives';

type ReferenceKind = { key: keyof ConnectionReferences; label: string; hint: string };

/** Ordered by how likely users can fix them; only kinds with a real count > 0 are shown. */
const REFERENCE_KINDS: ReferenceKind[] = [
  { key: 'datasets', label: '数据集', hint: '在数据集页面删除或改绑相关数据集' },
  { key: 'bindings', label: '数据集绑定', hint: '在数据集的绑定配置中解除该连接' },
  { key: 'routes', label: '路由', hint: '在数据源路由中解除该连接' },
  { key: 'zones', label: '区服', hint: '在区服管理中更换或清空主/备数据源' },
  { key: 'environments', label: '环境', hint: '在游戏环境设置中更换或清空数据源' },
];

export function ConnectionDeleteDialog({
  source,
  onClose,
  onDeleted,
}: {
  source: Connection;
  onClose: () => void;
  onDeleted: (item: Connection) => void;
}) {
  const [references, setReferences] = useState<ConnectionReferences | null>(null);
  const [loadError, setLoadError] = useState('');
  const [deleteError, setDeleteError] = useState('');
  const [busy, setBusy] = useState(false);
  const cancelButton = useRef<HTMLButtonElement>(null);
  const load = useCallback(async () => {
    setLoadError('');
    setReferences(null);
    try {
      setReferences(await connectionReferences(source.id));
    } catch (error) {
      setLoadError(error instanceof Error ? error.message : '无法获取引用信息');
    }
  }, [source.id]);
  useEffect(() => {
    void load();
  }, [load]);
  useEffect(() => {
    cancelButton.current?.focus();
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [onClose]);
  const blocking = REFERENCE_KINDS.filter((kind) => (references?.[kind.key] ?? 0) > 0);
  const remove = async () => {
    setBusy(true);
    setDeleteError('');
    try {
      await deleteConnection(source);
      onDeleted(source);
    } catch (error) {
      // The server remains the source of truth: a race that added references after the
      // preview must surface its real reason here, not a silent client-side failure.
      setDeleteError(error instanceof Error ? error.message : '删除失败');
      void load();
    } finally {
      setBusy(false);
    }
  };
  return (
    <div
      className="dp-dialog-backdrop"
      role="presentation"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) onClose();
      }}
    >
      <section className="dp-dialog dp-delete-dialog" role="dialog" aria-modal="true" aria-labelledby="dp-delete-title">
        <div className="dp-section-head">
          <div>
            <span className="dp-eyebrow">DELETE CONNECTION</span>
            <h2 id="dp-delete-title">删除连接「{source.name}」</h2>
          </div>
          <button type="button" aria-label="关闭删除确认" onClick={onClose}>
            <X size={20} />
          </button>
        </div>
        <StatusMessage busy={!references && !loadError} error={loadError} retry={() => void load()} />
        {references && (
          <>
            {blocking.length > 0 ? (
              <div className="dp-delete-blocked" role="alert">
                <p className="dp-delete-warning">
                  <ShieldAlert size={18} />
                  该连接仍被以下对象引用，删除会被服务端拒绝：
                </p>
                <ul>
                  {blocking.map((kind) => (
                    <li key={kind.key}>
                      <b>
                        {kind.label} {references[kind.key]} 项
                      </b>
                      <small>{kind.hint}</small>
                    </li>
                  ))}
                </ul>
                <p className="dp-help">请先解除上述引用后再删除；本对话框每次打开都会重新查询真实引用。</p>
              </div>
            ) : (
              <p className="dp-delete-warning">
                <Trash2 size={18} />
                当前没有数据集、绑定、路由、区服或环境引用该连接。删除后配置与验证记录不可恢复。
              </p>
            )}
            <StatusMessage error={deleteError} retry={() => void load()} />
            <div className="dp-actions">
              {blocking.length === 0 && (
                <button className="danger" disabled={busy} onClick={() => void remove()}>
                  <Trash2 size={16} />
                  {busy ? '正在删除…' : '确认删除'}
                </button>
              )}
              <button type="button" ref={cancelButton} disabled={busy} onClick={onClose}>
                {blocking.length > 0 ? '知道了' : '取消'}
              </button>
              <button type="button" aria-label="重新检查引用" disabled={busy} onClick={() => void load()}>
                <RefreshCw size={16} />
                重新检查
              </button>
            </div>
          </>
        )}
        {references === null && loadError && (
          <div className="dp-actions">
            <button type="button" ref={cancelButton} onClick={onClose}>
              关闭
            </button>
          </div>
        )}
      </section>
    </div>
  );
}
