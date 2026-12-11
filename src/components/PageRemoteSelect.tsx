import { useEffect, useState } from 'react';
import { readModule } from '../adminApi';
import { emptyFormValue } from '../pageFormRules';
import type { PageField } from '../pageSchema';
import { outlineTree, type OutlineNode } from '../pageOutline';
import { readPagePath } from './pageReadPath';
import { PageRemoteTreePicker } from './PageRemoteTreePicker';
import { searchGameItemOptions, searchServerOptions } from '../enterpriseApi';
import { useScope } from '../scope';

type Option = { value: string; label: string };
type Lookup = NonNullable<NonNullable<PageField['remote']>['options']>;
type LookupState = { busy?: boolean; options?: Option[]; roots?: OutlineNode[]; detached?: boolean; failed?: boolean };

export function PageRemoteSelect({
  field,
  lookup,
  parent,
  value,
  preview,
  lazy = false,
  onChange,
}: {
  field: PageField & { disabled: boolean };
  lookup?: Lookup;
  parent?: unknown;
  value: unknown;
  preview: boolean;
  lazy?: boolean;
  onChange: (value: string) => void;
}) {
  const [search, setSearch] = useState('');
  const [revision, setRevision] = useState(0);
  const [state, setState] = useState<LookupState>({ busy: true });
  const { gameId, environmentId } = useScope();
  const zones = field.type === 'zoneSelect';
  const items = field.type === 'itemSelect';
  const builtin = zones || items;
  const itemModule = items ? field.itemOptionsModule : undefined;
  const tree = field.type === 'treeSelect';
  const dependent = !!lookup?.fromField;
  const configured = zones
    ? gameId != null
    : items
      ? gameId != null && environmentId != null && !!itemModule
      : !!lookup;
  const canSearch = !field.disabled && !preview && configured && (!dependent || !emptyFormValue(parent));
  const ready = canSearch && (!lazy || !!search.trim());
  const input = dependent ? parent : search.trim();
  useEffect(() => {
    if (!ready) return;
    const controller = new AbortController();
    const timeout = setTimeout(
      () => {
        setState({ busy: true });
        const request = zones
          ? searchServerOptions(String(input), controller.signal)
          : itemModule
            ? searchGameItemOptions(itemModule, String(input), controller.signal)
            : lookup && readModule(lookup.moduleKey, { [lookup.parameter]: input }, controller.signal);
        void request
          ?.then((response) => {
            if (controller.signal.aborted) return;
            const rows = builtin ? response : readPagePath(response, lookup?.path);
            if (!Array.isArray(rows)) throw new Error('Invalid option list');
            const parentField = lookup?.parentField;
            if (tree && lookup && parentField) {
              const nodes = rows.slice(0, 100).map((row) => ({
                id: readPagePath(row, lookup.valueField),
                label: readPagePath(row, lookup.labelField),
                parent: readPagePath(row, parentField),
              }));
              const result = outlineTree(nodes, { mode: 'tree', id: 'id', parent: 'parent', label: 'label' });
              if ('error' in result) throw new Error(result.error);
              setState(result);
              return;
            }
            const options = new Map<string, Option>();
            for (const row of rows.slice(0, 100)) {
              const key = readPagePath(row, builtin ? 'id' : lookup?.valueField);
              const label = readPagePath(row, builtin ? 'name' : lookup?.labelField);
              if (
                (typeof key === 'string' || typeof key === 'number') &&
                typeof label === 'string' &&
                String(key) !== ''
              )
                options.set(String(key), { value: String(key), label });
            }
            setState({ options: [...options.values()] });
          })
          .catch(() => {
            if (!controller.signal.aborted) setState({ failed: true });
          });
      },
      dependent ? 0 : 250,
    );
    return () => {
      clearTimeout(timeout);
      controller.abort();
    };
  }, [builtin, dependent, input, itemModule, lookup, ready, revision, tree, zones]);

  const options = ready ? (state.options ?? []) : [];
  const label = field.label || field.key;
  const selected = value == null ? '' : String(value);
  const disabled = !canSearch || (ready ? !!state.busy || !!state.failed : !selected);
  return (
    <div className="field-card">
      {!dependent && (
        <input
          type="search"
          aria-label={`搜索${label}`}
          maxLength={builtin ? 100 : 200}
          value={search}
          disabled={!canSearch}
          onChange={(event) => {
            const value = event.target.value;
            if (value.trim() !== search.trim()) setState({ busy: true });
            setSearch(value);
          }}
        />
      )}
      {zones && !preview && gameId == null && <small className="muted">请选择游戏。</small>}
      {items && !preview && (gameId == null || environmentId == null) && (
        <small className="muted">请选择游戏和环境。</small>
      )}
      {lazy && canSearch && !ready && <small className="muted">输入名称或 ID 查询物品。</small>}
      {tree ? (
        <PageRemoteTreePicker
          label={label}
          roots={ready ? (state.roots ?? []) : []}
          detached={ready && !!state.detached}
          selected={selected}
          disabled={disabled}
          choose={onChange}
        />
      ) : (
        <select
          aria-label={label}
          name={field.key}
          required={field.required}
          disabled={disabled}
          value={selected}
          onChange={(event) => onChange(event.target.value)}
        >
          <option value="">请选择</option>
          {selected && !options.some((option) => option.value === selected) && (
            <option value={selected}>{selected}</option>
          )}
          {options.map((option) => (
            <option key={option.value} value={option.value}>
              {option.label}
            </option>
          ))}
        </select>
      )}
      {ready && state.busy && <small role="status">正在读取选项…</small>}
      {tree && ready && state.roots?.length === 0 && <small className="muted">暂无可选节点</small>}
      {ready && state.failed && (
        <button type="button" className="outline" onClick={() => setRevision((current) => current + 1)}>
          重试读取{label}
        </button>
      )}
    </div>
  );
}
