import { useContext, useEffect, useMemo, useState } from 'react';
import { ArrowDown, ArrowUp, ArrowUpDown, RefreshCw, Search } from 'lucide-react';
import type { PageComponent } from '../pageSchema';
import { PageOutputContext, type PageOutputValue } from './PageOutputContext';

type Row = Record<string, unknown>;
type Column = NonNullable<PageComponent['columns']>[number];
const collator = new Intl.Collator('zh-CN', { numeric: true, sensitivity: 'base' });
const decimal = /^([+-]?)(\d+)(?:\.(\d+))?$/;

function rowObject(value: unknown): value is Row {
  return !!value && typeof value === 'object' && !Array.isArray(value);
}

function outputValue(value: unknown): value is PageOutputValue {
  return typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean';
}

function records(value: unknown): Row[] {
  if (Array.isArray(value)) return value.filter(rowObject);
  if (rowObject(value)) return Array.isArray(value.items) ? value.items.filter(rowObject) : [value];
  return [];
}

function display(value: unknown, column: Column) {
  if (value == null) return '';
  if (column.format === 'boolean' && typeof value === 'boolean') return value ? '是' : '否';
  if (column.format === 'datetime' && typeof value === 'string') {
    const date = new Date(value);
    if (Number.isFinite(date.getTime())) return date.toLocaleString();
  }
  if (typeof value === 'object') return JSON.stringify(value);
  return String(value);
}

function compare(left: unknown, right: unknown, column: Column, descending: boolean) {
  if (left == null || right == null) return left == null ? (right == null ? 0 : 1) : -1;
  let order =
    typeof left === 'number' && typeof right === 'number'
      ? left - right
      : collator.compare(display(left, column), display(right, column));
  if (
    column.format === 'number' &&
    (typeof left === 'number' || typeof left === 'string') &&
    (typeof right === 'number' || typeof right === 'string')
  ) {
    order = compareDecimal(String(left), String(right)) ?? order;
  }
  return descending ? -order : order;
}

function compareDecimal(left: string, right: string) {
  const a = left.length <= 160 ? decimal.exec(left) : null;
  const b = right.length <= 160 ? decimal.exec(right) : null;
  if (!a || !b) return undefined;
  const scale = Math.max(a[3]?.length ?? 0, b[3]?.length ?? 0);
  const scaled = (parts: RegExpExecArray) => BigInt(parts[1] + parts[2] + (parts[3] ?? '').padEnd(scale, '0'));
  const x = scaled(a);
  const y = scaled(b);
  return x < y ? -1 : x > y ? 1 : 0;
}

export function PageDataTable({
  component,
  value,
  refresh,
}: {
  component: PageComponent;
  value: unknown;
  refresh: () => void;
}) {
  const rows = useMemo(() => records(value), [value]);
  const columns = useMemo<Column[]>(
    () =>
      component.columns?.length ? component.columns : Object.keys(rows[0] || {}).map((key) => ({ key, label: key })),
    [component.columns, rows],
  );
  const [term, setTerm] = useState('');
  const [page, setPage] = useState(0);
  const [sort, setSort] = useState<{ key: string; descending: boolean }>();
  const [selection, setSelection] = useState<{ rows: Row[]; columns: string[]; selected: Set<Row> }>();
  const searchable = columns.filter((column) => column.filterable ?? component.filterable);
  const selectedSort = columns.find((column) => column.key === sort?.key);
  const search = term.trim().toLocaleLowerCase();
  const filtered =
    search && searchable.length
      ? rows.filter((row) =>
          searchable.some((column) => display(row[column.key], column).toLocaleLowerCase().includes(search)),
        )
      : rows;
  const ordered =
    selectedSort && sort
      ? [...filtered].sort((a, b) => compare(a[sort.key], b[sort.key], selectedSort, sort.descending))
      : filtered;
  const pageSize = Math.max(1, Math.min(Math.floor(component.pageSize || 20), 200));
  const totalPages = Math.max(1, Math.ceil(ordered.length / pageSize));
  const currentPage = Math.min(page, totalPages - 1);
  const visible = component.pagination ? ordered.slice(currentPage * pageSize, (currentPage + 1) * pageSize) : ordered;
  const title = component.title || '数据表';
  const outputs = useContext(PageOutputContext);
  const select = outputs?.select;
  const selected = outputs && Object.prototype.hasOwnProperty.call(outputs.outputs, component.id);
  const outputColumns = component.outputColumns;
  const multiple = component.outputSelection === 'multiple';
  const selectedRows =
    selected && selection?.rows === rows && selection.columns === outputColumns ? selection.selected : undefined;
  useEffect(() => {
    if (!outputColumns) return;
    return () => select?.(component.id);
  }, [component.id, outputColumns, multiple, rows, select]);

  function updateSelection(row: Row, checked: boolean) {
    if (!outputColumns) return;
    const next = new Set(selectedRows);
    if (checked) next.add(row);
    else next.delete(row);
    setSelection({ rows, columns: outputColumns, selected: next });
    if (!next.size) {
      select?.(component.id);
      return;
    }
    const orderedSelection = rows.filter((item) => next.has(item));
    select?.(
      component.id,
      Object.fromEntries(
        outputColumns.map((key) => [key, orderedSelection.map((item) => item[key] as PageOutputValue)]),
      ),
    );
  }

  return (
    <section className="panel dynamic-component dynamic-table" aria-label={title}>
      <div className="panel-head">
        <h3>{title}</h3>
        {component.refreshable && (
          <button type="button" className="outline" onClick={refresh}>
            <RefreshCw size={14} /> 刷新
          </button>
        )}
      </div>
      {searchable.length > 0 && (
        <label className="toolbar">
          <Search size={14} aria-hidden="true" />
          <input
            type="search"
            aria-label={`筛选${title}`}
            placeholder="筛选当前结果"
            value={term}
            onChange={(event) => {
              setTerm(event.target.value);
              setPage(0);
            }}
          />
        </label>
      )}
      {visible.length > 0 ? (
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                {!!outputColumns?.length && <th scope="col">行选择</th>}
                {columns.map((column) => {
                  const active = sort?.key === column.key;
                  const Icon = active ? (sort.descending ? ArrowDown : ArrowUp) : ArrowUpDown;
                  return (
                    <th
                      key={column.key}
                      scope="col"
                      aria-sort={active ? (sort.descending ? 'descending' : 'ascending') : undefined}
                      style={{ textAlign: column.align }}
                    >
                      {(column.sortable ?? component.sortable) ? (
                        <button
                          type="button"
                          className="page-column-sort"
                          onClick={() => {
                            setPage(0);
                            setSort({ key: column.key, descending: active && !sort.descending });
                          }}
                        >
                          {column.label || column.key} <Icon size={14} aria-hidden="true" />
                        </button>
                      ) : (
                        column.label || column.key
                      )}
                    </th>
                  );
                })}
              </tr>
            </thead>
            <tbody>
              {visible.map((row, index) => (
                <tr key={index}>
                  {!!outputColumns?.length && (
                    <td>
                      {multiple ? (
                        <input
                          type="checkbox"
                          aria-label={`选择第 ${currentPage * pageSize + index + 1} 行`}
                          checked={selectedRows?.has(row) ?? false}
                          disabled={!outputColumns.every((key) => outputValue(row[key]))}
                          onChange={(event) => updateSelection(row, event.target.checked)}
                        />
                      ) : (
                        <button
                          type="button"
                          className="outline"
                          aria-label={`选择第 ${currentPage * pageSize + index + 1} 行`}
                          onClick={() =>
                            select?.(
                              component.id,
                              Object.fromEntries(
                                outputColumns.flatMap((key) => {
                                  const value = row[key];
                                  return outputValue(value) ? [[key, value]] : [];
                                }),
                              ),
                            )
                          }
                        >
                          选择
                        </button>
                      )}
                    </td>
                  )}
                  {columns.map((column) => {
                    const value = display(row[column.key], column);
                    const badge = column.format === 'badge' && column.badgeMap?.[value];
                    return (
                      <td key={column.key} style={{ textAlign: column.align }}>
                        {badge ? <span className={`badge ${badge}`}>{value}</span> : value}
                      </td>
                    );
                  })}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : (
        <p className="muted dynamic-empty">{search ? '没有匹配的结果' : component.emptyText || '暂无数据'}</p>
      )}
      {component.pagination && totalPages > 1 && (
        <div className="toolbar">
          <button
            type="button"
            className="outline"
            disabled={currentPage === 0}
            onClick={() => setPage(currentPage - 1)}
          >
            上一页
          </button>
          <span role="status">
            第 {currentPage + 1} / {totalPages} 页 · {ordered.length} 行
          </span>
          <button
            type="button"
            className="outline"
            disabled={currentPage === totalPages - 1}
            onClick={() => setPage(currentPage + 1)}
          >
            下一页
          </button>
        </div>
      )}
      {selected && (
        <div className="toolbar">
          {multiple && <span role="status">已选 {selectedRows?.size ?? 0} 行</span>}
          <button
            type="button"
            className="outline"
            onClick={() => {
              setSelection(undefined);
              select?.(component.id);
            }}
          >
            清除行选择
          </button>
        </div>
      )}
    </section>
  );
}
