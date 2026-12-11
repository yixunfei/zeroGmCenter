import { useEffect, useRef, useState } from 'react';
import { FileClock, Trash2 } from 'lucide-react';
import { useNotice } from '../../notifications';
import { deleteBinding, saveBinding } from '../api';
import type { Binding, ConnectorType, Route } from '../types';
import { StatusMessage } from '../components/Primitives';
import { PaginationRegistrationEditor, type PaginationMode } from './PaginationRegistrationEditor';
import {
  bindingReadModeSummary,
  cursorProtocolToForm,
  offsetProtocolToForm,
  paginationSlotsFor,
  protocolToForm,
  type HttpCursorPaginationForm,
  type HttpOffsetPaginationForm,
  type HttpPaginationForm,
  type PaginationSlots,
} from './paginationRegistration';

const SAVE_BUSY_HINT = '正在保存分页登记，请等待保存完成';

/**
 * Save-lifecycle coordination of the binding list (H03-UI-ASYNC-01): at most one editor open,
 * the saving entry's id tracked so every entry that could unmount an editor is disabled while a
 * save is in flight, and completions identity-checked so a late result (success or failure)
 * after the list was replaced only surfaces its notice — it never closes an editor or refreshes
 * the directory over a freshly mounted view.
 */
function useEditorLifecycle(refresh: () => void) {
  const [editingId, setEditingId] = useState<number | null>(null);
  const [savingId, setSavingId] = useState<number | null>(null);
  const editingRef = useRef<number | null>(null);
  editingRef.current = editingId;
  const alive = useRef(true);
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
    };
  }, []);
  /** Closes the finished editor and refreshes the directory — but only if it is still the open editor. */
  const saveCompleted = (bindingId: number) => {
    if (!alive.current || editingRef.current !== bindingId) return;
    setEditingId(null);
    refresh();
  };
  return { editingId, setEditingId, setSavingId, saveBusy: savingId !== null, saveCompleted };
}

/**
 * Dataset binding list. HTTP bindings additionally show their read-mode summary and offer an
 * inline pagination registration editor (register, adjust or explicitly remove); the connector
 * type always comes from the real connection list, never from names or paths.
 */
export function BindingList({
  bindings,
  routes,
  connectionTypes,
  refresh,
}: {
  bindings: Binding[];
  routes: Route[];
  connectionTypes: Record<number, ConnectorType>;
  refresh: () => void;
}) {
  const notice = useNotice();
  const { editingId, setEditingId, setSavingId, saveBusy, saveCompleted } = useEditorLifecycle(refresh);
  const remove = async (binding: Binding) => {
    if (!window.confirm(`删除数据映射「${binding.name}」？这不会删除原始数据库中的数据。`)) return;
    try {
      await deleteBinding(binding);
      notice.success('数据映射已删除');
      refresh();
    } catch (error) {
      notice.error(error, '无法删除数据映射');
    }
  };
  return (
    <div className="dp-binding-list">
      {bindings.map((binding) => (
        <BindingRow
          key={binding.id}
          binding={binding}
          referenced={routes.some((route) => route.bindingId === binding.id)}
          http={connectionTypes[binding.dataSourceId] === 'HTTP_JSON'}
          editing={editingId === binding.id}
          saveBusy={saveBusy}
          onToggle={() => setEditingId(editingId === binding.id ? null : binding.id)}
          onRemove={() => void remove(binding)}
          onEditorClose={() => setEditingId(null)}
          onEditorSaved={saveCompleted}
          onEditorBusyChange={(busy) => setSavingId(busy ? binding.id : null)}
        />
      ))}
    </div>
  );
}

/** One binding entry: name, read-mode badge, mapping summary and the pagination editor toggle. */
function BindingRow({
  binding,
  referenced,
  http,
  editing,
  saveBusy,
  onToggle,
  onRemove,
  onEditorClose,
  onEditorSaved,
  onEditorBusyChange,
}: {
  binding: Binding;
  referenced: boolean;
  http: boolean;
  editing: boolean;
  saveBusy: boolean;
  onToggle: () => void;
  onRemove: () => void;
  onEditorClose: () => void;
  onEditorSaved: (bindingId: number) => void;
  onEditorBusyChange: (busy: boolean) => void;
}) {
  return (
    <article>
      <div className="dp-section-head">
        <b>{binding.name}</b>
        <div className="dp-actions">
          {http && (
            <button
              type="button"
              disabled={saveBusy}
              title={saveBusy ? SAVE_BUSY_HINT : undefined}
              aria-expanded={editing}
              aria-label={`分页登记 ${binding.name}`}
              onClick={onToggle}
            >
              <FileClock size={16} />
              分页登记
            </button>
          )}
          <button
            type="button"
            disabled={referenced || saveBusy}
            title={referenced ? '先切换或删除引用此映射的路由' : saveBusy ? SAVE_BUSY_HINT : '删除未使用的映射'}
            aria-label={`删除映射 ${binding.name}`}
            onClick={onRemove}
          >
            <Trash2 size={16} />
          </button>
        </div>
      </div>
      <span className="dp-badge">{binding.distribution === 'SHARED_OBJECT' ? '共享对象' : '独占对象'}</span>
      {http && (
        <span
          className={`dp-badge ${binding.httpPagination || binding.httpOffsetPagination || binding.httpCursorPagination ? 'success' : ''}`}
        >
          {bindingReadModeSummary(binding.httpPagination, binding.httpOffsetPagination, binding.httpCursorPagination)}
        </span>
      )}
      <p>{binding.mapping.map((field) => `${field.logical} ← ${field.physical}`).join(' · ')}</p>
      <small>
        {binding.scopeColumns.length} 个强制范围字段 · {binding.fixedFilters.length} 个固定条件
      </small>
      {http && editing && (
        <PaginationBindingEditor
          binding={binding}
          onClose={onEditorClose}
          onSaved={onEditorSaved}
          onBusyChange={onEditorBusyChange}
        />
      )}
    </article>
  );
}

/** The mode a binding's current registration maps to; preview when it carries none. */
function bindingPaginationMode(binding: Binding): PaginationMode {
  if (binding.httpCursorPagination) return 'cursor';
  if (binding.httpOffsetPagination) return 'offset';
  if (binding.httpPagination) return 'paged';
  return 'preview';
}

/**
 * The full save payload of one binding: every loaded field preserved, the current version carried
 * (a concurrent change surfaces as a clear conflict), and all three protocol slots taken
 * verbatim from the converted form slots.
 */
function bindingSavePayload(binding: Binding, slots: PaginationSlots) {
  return {
    datasetId: binding.datasetId,
    dataSourceId: binding.dataSourceId,
    name: binding.name,
    namespace: binding.namespace,
    object: binding.object,
    mapping: binding.mapping,
    fixedFilters: binding.fixedFilters,
    scopeColumns: binding.scopeColumns,
    distribution: binding.distribution,
    enabled: binding.enabled,
    version: binding.version,
    httpPagination: slots.httpPagination,
    httpOffsetPagination: slots.httpOffsetPagination,
    httpCursorPagination: slots.httpCursorPagination,
  };
}

/**
 * Inline editor for one binding's pagination registration. Exactly one protocol is edited at a
 * time and the payload carries BOTH slots explicitly (see {@link bindingSavePayload}), so
 * switching page ↔ offset ↔ cursor ↔ preview is always an explicit, mutually exclusive choice.
 * A failed save keeps the editor open with all inputs and the error visible; a completion that
 * arrives after the editor was unmounted (parent switched project/dataset) only reports the
 * global notice.
 */
function PaginationBindingEditor({
  binding,
  onClose,
  onSaved,
  onBusyChange,
}: {
  binding: Binding;
  onClose: () => void;
  onSaved: (bindingId: number) => void;
  onBusyChange: (busy: boolean) => void;
}) {
  const [mode, setMode] = useState<PaginationMode>(() => bindingPaginationMode(binding));
  const [form, setForm] = useState<HttpPaginationForm>(() => protocolToForm(binding.httpPagination));
  const [offsetForm, setOffsetForm] = useState<HttpOffsetPaginationForm>(() =>
    offsetProtocolToForm(binding.httpOffsetPagination),
  );
  const [cursorForm, setCursorForm] = useState<HttpCursorPaginationForm>(() =>
    cursorProtocolToForm(binding.httpCursorPagination),
  );
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const mounted = useRef(true);
  useEffect(
    () => () => {
      mounted.current = false;
    },
    [],
  );
  const notice = useNotice();
  const save = async () => {
    const slots = paginationSlotsFor(mode, form, offsetForm, cursorForm);
    if (slots === 'invalid') {
      setError('分页登记存在未填或越界的字段，请修正后再保存');
      return;
    }
    setBusy(true);
    onBusyChange(true);
    setError('');
    try {
      await saveBinding(bindingSavePayload(binding, slots), binding.id);
      notice.success(
        slots.httpPagination || slots.httpOffsetPagination || slots.httpCursorPagination
          ? '分页登记已保存'
          : '分页登记已移除，恢复为单次响应预览',
      );
      onSaved(binding.id);
    } catch (failure) {
      if (mounted.current) setError(failure instanceof Error ? failure.message : '保存失败');
      else notice.error(failure, '分页登记保存失败');
    } finally {
      if (mounted.current) setBusy(false);
      onBusyChange(false);
    }
  };
  return (
    <div className="dp-pagination-binding-editor">
      <StatusMessage error={error} />
      <PaginationRegistrationEditor
        mode={mode}
        onModeChange={setMode}
        form={form}
        offsetForm={offsetForm}
        cursorForm={cursorForm}
        onFormChange={setForm}
        onOffsetFormChange={setOffsetForm}
        onCursorFormChange={setCursorForm}
        disabled={busy}
        wasRegistered={!!binding.httpPagination || !!binding.httpOffsetPagination || !!binding.httpCursorPagination}
        registeredMode={bindingPaginationMode(binding)}
      />
      <div className="dp-actions">
        <button className="primary" disabled={busy} onClick={() => void save()}>
          {busy ? '正在保存…' : '保存分页登记'}
        </button>
        <button type="button" disabled={busy} onClick={onClose}>
          取消
        </button>
      </div>
    </div>
  );
}
