import { useEffect, useState } from 'react';
import {
  ArrowUpRight,
  CheckCircle2,
  Copy,
  Database,
  KeyRound,
  Pencil,
  Plus,
  RefreshCw,
  RotateCcw,
  SearchX,
  Trash2,
  Unplug,
} from 'lucide-react';
import { useNotice } from '../../notifications';
import { listConnections, testConnection } from '../api';
import { CONNECTORS, type Connection } from '../types';
import { useRemote } from '../useRemote';
import { EmptyState, StatusMessage } from '../components/Primitives';
import {
  badgeOf,
  checkMetaOf,
  emptyConnectionFilters,
  filterConnections,
  type ConnectionFilterState,
} from './connectionStatus';
import { ConnectionDeleteDialog } from './ConnectionDeleteDialog';
import { ConnectionEditor } from './ConnectionEditor';
import { ConnectionFilters } from './ConnectionFilters';
import { CredentialRotateDialog } from './CredentialRotateDialog';
import { SourceInspector } from './SourceInspector';

export function ConnectionsPanel() {
  const remote = useRemote(listConnections);
  const [editing, setEditing] = useState<Connection | 'new' | null>(null);
  const [copying, setCopying] = useState<Connection | null>(null);
  const [deleting, setDeleting] = useState<Connection | null>(null);
  const [rotating, setRotating] = useState<Connection | null>(null);
  const [selected, setSelected] = useState<Connection | null>(null);
  const [busy, setBusy] = useState<number | null>(null);
  const [filters, setFilters] = useState(emptyConnectionFilters);
  const notice = useNotice();
  const test = useConnectionTest(setBusy, remote.refresh);
  const items = remote.value || [];
  const visible = filterConnections(items, filters);
  const remove = (item: Connection) => {
    setDeleting(null);
    if (selected?.id === item.id) setSelected(null);
    remote.refresh();
    notice.success('连接已删除');
  };
  const openEditor = (next: Connection | 'new') => {
    setCopying(null);
    setDeleting(null);
    setRotating(null);
    setSelected(null);
    setEditing(next);
  };
  const openCopy = (item: Connection) => {
    setEditing(null);
    setDeleting(null);
    setRotating(null);
    setSelected(null);
    setCopying(item);
  };
  // 列表刷新后按 id 对齐选择：保持选择指向最新数据，连接消失时关闭浏览面板与删除确认。
  useEffect(() => {
    if (!remote.value) return;
    const present = (id: number) => remote.value?.some((item) => item.id === id) ?? false;
    setSelected((current) => (current && present(current.id) ? current : null));
    setDeleting((current) => (current && present(current.id) ? current : null));
    setCopying((current) => (current && present(current.id) ? current : null));
    setRotating((current) => (current && present(current.id) ? current : null));
  }, [remote.value]);
  // 筛选变化时同步选择：被筛选隐藏的连接不再保留详情面板，避免残留不可见连接的内容。
  const applyFilters = (next: ConnectionFilterState) => {
    setFilters(next);
    if (selected && !filterConnections(items, next).some((item) => item.id === selected.id)) setSelected(null);
  };
  const idle = !remote.busy && !remote.error;
  return (
    <div className="dp-workspace">
      <div className="dp-section-head">
        <div>
          <h2>数据连接</h2>
          <p>连接一次，按业务建立不同的数据映射。</p>
        </div>
        <div className="dp-actions">
          <button onClick={remote.refresh} aria-label="刷新数据连接">
            <RefreshCw size={16} />
          </button>
          <button
            className="primary"
            onClick={() => {
              setSelected(null);
              setEditing('new');
            }}
          >
            <Plus size={16} />
            新增连接
          </button>
        </div>
      </div>
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      {editing && (
        <ConnectionEditor
          key={editing === 'new' ? 'new' : `${editing.id}:${editing.version}`}
          editing={editing === 'new' ? undefined : editing}
          onClose={() => setEditing(null)}
          onSaved={(item) => {
            setEditing(null);
            setSelected(item);
            remote.refresh();
          }}
        />
      )}
      {copying && !editing && (
        <ConnectionEditor
          key={`copy:${copying.id}:${copying.version}`}
          copyFrom={copying}
          onClose={() => setCopying(null)}
          onSaved={(item) => {
            setCopying(null);
            setSelected(item);
            remote.refresh();
          }}
        />
      )}
      {deleting && !editing && !copying && (
        <ConnectionDeleteDialog source={deleting} onClose={() => setDeleting(null)} onDeleted={remove} />
      )}
      {rotating && !editing && !copying && !deleting && (
        <CredentialRotateDialog
          source={rotating}
          onClose={() => setRotating(null)}
          onRotated={(item) => {
            setRotating(null);
            remote.refresh();
            notice.success(`凭据已轮换并验证：${item.name}`);
          }}
        />
      )}
      {idle && !editing && items.length === 0 && (
        <EmptyState title="让业务数据在这里汇合">
          从一个数据库或 API 开始。无需填写 JSON，也不需要先创建区服。
        </EmptyState>
      )}
      {idle && items.length > 0 && (
        <ConnectionFilters value={filters} onChange={applyFilters} shown={visible.length} total={items.length} />
      )}
      {idle && !editing && items.length > 0 && visible.length === 0 && (
        <EmptyState
          icon={<SearchX size={26} />}
          title="没有符合筛选条件的连接"
          action={
            <button type="button" onClick={() => applyFilters(emptyConnectionFilters())}>
              <RotateCcw size={15} />
              清空筛选
            </button>
          }
        >
          调整搜索词或筛选条件；清空后恢复全部连接。
        </EmptyState>
      )}
      <div className="dp-source-grid">
        {visible.map((item) => (
          <ConnectionCard
            key={item.id}
            item={item}
            busy={busy === item.id}
            selected={selected?.id === item.id}
            onTest={() => void test(item)}
            onInspect={() => {
              setEditing(null);
              setCopying(null);
              setSelected(item);
            }}
            onEdit={() => openEditor(item)}
            onCopy={() => openCopy(item)}
            onRotate={
              item.settings.databaseType === 'HTTP_JSON'
                ? undefined
                : () => {
                    setEditing(null);
                    setCopying(null);
                    setDeleting(null);
                    setRotating(item);
                  }
            }
            onDelete={() => {
              setEditing(null);
              setCopying(null);
              setDeleting(item);
            }}
          />
        ))}
      </div>
      {selected && !editing && (
        <SourceInspector
          key={`${selected.id}:${selected.version}`}
          source={selected}
          onClose={() => setSelected(null)}
        />
      )}
    </div>
  );
}

function ConnectionCard({
  item,
  busy,
  selected,
  onTest,
  onInspect,
  onEdit,
  onCopy,
  onRotate,
  onDelete,
}: {
  item: Connection;
  busy: boolean;
  selected: boolean;
  onTest: () => void;
  onInspect: () => void;
  onEdit: () => void;
  onCopy: () => void;
  onRotate?: () => void;
  onDelete: () => void;
}) {
  const badge = badgeOf(item);
  return (
    <article className={`dp-source-card ${selected ? 'selected' : ''}`}>
      <div className="dp-card-top">
        <span className="dp-source-icon">
          <Database size={21} />
        </span>
        <span className={`dp-badge ${badge.tone}`}>{badge.label}</span>
      </div>
      <h3>{item.name}</h3>
      <p>
        {CONNECTORS[item.settings.databaseType].label} <span>·</span> {item.settings.databaseName || '游戏接口'}
      </p>
      <small className="dp-endpoint">
        {item.settings.host ? `${item.settings.host}:${item.settings.port}` : '使用登记的 API 地址与鉴权'}
      </small>
      <small className="dp-check-meta" title="最近一次检查的结果，不代表当前实时状态">
        {checkMetaOf(item)}
      </small>
      {item.lastTestError && <p className="dp-inline-error">{item.lastTestError}</p>}
      <div className="dp-card-actions">
        <button onClick={onInspect} disabled={!item.enabled}>
          浏览数据
          <ArrowUpRight size={15} />
        </button>
        <button disabled={busy || !item.enabled} onClick={onTest} aria-label={`验证 ${item.name}`}>
          {item.lastTestSuccess ? <CheckCircle2 size={16} /> : <Unplug size={16} />}
        </button>
        <button onClick={onCopy} aria-label={`复制 ${item.name}`} title="复制此连接的非秘密配置，密码需重新输入">
          <Copy size={16} />
        </button>
        {onRotate && (
          <button
            onClick={onRotate}
            aria-label={`轮换凭据 ${item.name}`}
            title="轮换数据库密码：先验证新密码，成功后才替换"
          >
            <KeyRound size={16} />
          </button>
        )}
        <button onClick={onEdit} aria-label={`编辑 ${item.name}`}>
          <Pencil size={16} />
        </button>
        <button onClick={onDelete} aria-label={`删除 ${item.name}`}>
          <Trash2 size={16} />
        </button>
      </div>
    </article>
  );
}

function useConnectionTest(setBusy: (id: number | null) => void, refresh: () => void) {
  const notice = useNotice();
  const test = async (item: Connection) => {
    setBusy(item.id);
    try {
      const result = await testConnection(item.id);
      if (result.success) notice.success(`验证完成：${result.message}`);
      else notice.error(new Error(result.message), '连接验证失败');
      refresh();
    } catch (error) {
      notice.error(error, '无法验证连接');
    } finally {
      setBusy(null);
    }
  };
  return test;
}
