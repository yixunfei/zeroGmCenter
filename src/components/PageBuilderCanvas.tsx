import { useRef, useState, type DragEvent, type KeyboardEvent } from 'react';
import { ArrowDown, ArrowUp, Copy, GripVertical, Plus, Redo2, Trash2, Undo2 } from 'lucide-react';
import {
  COMPONENT_LABELS,
  createComponent,
  type ComponentType,
  type PageComponent,
  type PageLayout,
  type PageSchema,
} from '../pageSchema';
import {
  canPlace,
  cloneComponent,
  componentEntries,
  insertComponent,
  MAX_PAGE_COMPONENTS,
  moveComponent,
  updateComponent,
} from '../pageTree';
import './pageBuilder.css';

const viewports = { desktop: '桌面', tablet: '平板', mobile: '移动' } as const;
type Viewport = keyof typeof viewports;
type Transfer = { type: ComponentType } | { id: string };
type CanvasProps = {
  schema: PageSchema;
  selected?: string;
  onSelect: (id?: string) => void;
  onChange: (schema: PageSchema) => void;
  undo: () => void;
  redo: () => void;
  canUndo: boolean;
  canRedo: boolean;
};

function columnCount(layout: PageLayout, viewport: Viewport) {
  return viewport === 'desktop'
    ? layout.columns
    : viewport === 'tablet'
      ? layout.tabletColumns || layout.columns
      : layout.mobileColumns || 4;
}

export function PageBuilderCanvas({ schema, selected, onSelect, onChange, undo, redo, canUndo, canRedo }: CanvasProps) {
  const [viewport, setViewport] = useState<Viewport>('desktop');
  const drag = useRef<Transfer | undefined>(undefined);
  const entries = componentEntries(schema.components);
  const selectedEntry = entries.find((entry) => entry.component.id === selected);
  const containers = entries.filter(({ component }) => component.type === 'container');
  const title = (component: PageComponent) => component.title || COMPONENT_LABELS[component.type];

  function change(components: PageComponent[], id?: string) {
    if (components === schema.components) return;
    onChange({ ...schema, components });
    onSelect(id);
  }

  function add(type: ComponentType, parent: string | null, index?: number) {
    const item = createComponent(type, entries.length);
    if (entries.length >= MAX_PAGE_COMPONENTS || !canPlace(schema.components, item, parent)) return;
    change(insertComponent(schema.components, item, parent, index), item.id);
  }

  function shift(component: PageComponent, parent: string | null, index: number) {
    change(moveComponent(schema.components, component.id, parent, index), component.id);
  }

  function drop(event: DragEvent, parent: string | null, index?: number) {
    event.preventDefault();
    event.stopPropagation();
    const transfer = drag.current;
    drag.current = undefined;
    if (!transfer) return;
    if ('type' in transfer) add(transfer.type, parent, index);
    else {
      const source = entries.find(({ component }) => component.id === transfer.id);
      if (!source || (source.parent === parent && source.index === index)) return;
      change(moveComponent(schema.components, transfer.id, parent, index), transfer.id);
    }
  }

  function startDrag(event: DragEvent, transfer: Transfer) {
    event.stopPropagation();
    drag.current = transfer;
    event.dataTransfer?.setData('text/plain', 'type' in transfer ? transfer.type : transfer.id);
  }

  function shortcut(event: KeyboardEvent) {
    if (!(event.ctrlKey || event.metaKey) || !['z', 'y'].includes(event.key.toLowerCase())) return;
    if ((event.target as HTMLElement).closest('input, textarea, select, [contenteditable=true]')) return;
    event.preventDefault();
    if (event.shiftKey || event.key.toLowerCase() === 'y') redo();
    else undo();
  }

  function items(components: PageComponent[], parent: string | null, layout: PageLayout) {
    const columns = columnCount(layout, viewport);
    return (
      <div className="page-canvas-items" style={{ gridTemplateColumns: `repeat(${columns}, minmax(0, 1fr))` }}>
        {components.map((component, index) => {
          const span =
            viewport === 'desktop'
              ? component.layout?.span
              : viewport === 'tablet'
                ? component.layout?.tabletSpan
                : component.layout?.mobileSpan;
          return (
            <div
              key={component.id}
              draggable
              className={`canvas-component ${selected === component.id ? 'selected' : ''}`}
              style={{ gridColumn: `span ${Math.min(span || columns, columns)}` }}
              onDragStart={(event) => startDrag(event, { id: component.id })}
              onDragEnd={() => {
                drag.current = undefined;
              }}
              onDragOver={(event) => event.preventDefault()}
              onDrop={(event) => drop(event, parent, index)}
            >
              <div className="page-canvas-item-header">
                <GripVertical size={16} aria-hidden="true" />
                <button
                  type="button"
                  className="page-canvas-select"
                  onClick={() => onSelect(component.id)}
                  aria-pressed={selected === component.id}
                >
                  <b>{title(component)}</b>
                </button>
                <div className="canvas-actions">
                  <button
                    type="button"
                    className="icon-btn"
                    aria-label="上移"
                    disabled={index === 0}
                    onClick={() => shift(component, parent, index - 1)}
                  >
                    <ArrowUp size={14} />
                  </button>
                  <button
                    type="button"
                    className="icon-btn"
                    aria-label="下移"
                    disabled={index === components.length - 1}
                    onClick={() => shift(component, parent, index + 1)}
                  >
                    <ArrowDown size={14} />
                  </button>
                  <button
                    type="button"
                    className="icon-btn"
                    aria-label="复制"
                    disabled={entries.length + componentEntries([component]).length > MAX_PAGE_COMPONENTS}
                    onClick={() => {
                      const copy = cloneComponent(component);
                      change(insertComponent(schema.components, copy, parent, index + 1), copy.id);
                    }}
                  >
                    <Copy size={14} />
                  </button>
                  <button
                    type="button"
                    className="icon-btn danger-text"
                    aria-label="删除"
                    onClick={() => change(updateComponent(schema.components, component.id, null), parent ?? undefined)}
                  >
                    <Trash2 size={14} />
                  </button>
                </div>
              </div>
              {component.type === 'container' && (
                <section
                  className="page-canvas-container"
                  aria-label={`${title(component)}的子组件`}
                  onDragOver={(event) => event.preventDefault()}
                  onDrop={(event) => drop(event, component.id)}
                >
                  {items(component.children ?? [], component.id, component.childLayout ?? layout)}
                </section>
              )}
              {component.type === 'text' && component.content && (
                <p className="page-canvas-text">{component.content}</p>
              )}
            </div>
          );
        })}
        <div
          className="page-canvas-drop"
          onDragOver={(event) => event.preventDefault()}
          onDrop={(event) => drop(event, parent)}
        >
          {parent === null ? '拖入页面根级' : '拖入此容器'}
        </div>
      </div>
    );
  }

  return (
    <div className="page-canvas-workspace" onKeyDown={shortcut}>
      <aside className="component-palette">
        <b>添加组件</b>
        {(Object.keys(COMPONENT_LABELS) as ComponentType[]).map((type) => (
          <button
            type="button"
            key={type}
            aria-label={`添加${COMPONENT_LABELS[type]}`}
            draggable
            disabled={entries.length >= MAX_PAGE_COMPONENTS}
            onDragStart={(event) => startDrag(event, { type })}
            onDragEnd={() => {
              drag.current = undefined;
            }}
            onClick={() =>
              add(
                type,
                selectedEntry?.component.type === 'container'
                  ? selectedEntry.component.id
                  : (selectedEntry?.parent ?? null),
              )
            }
          >
            <Plus size={14} /> {COMPONENT_LABELS[type]}
          </button>
        ))}
        <b>组件树</b>
        <ul className="page-component-tree" aria-label="组件树">
          {entries.map(({ component, depth }) => (
            <li key={component.id} style={{ paddingInlineStart: (depth - 1) * 12 }}>
              <button type="button" aria-pressed={selected === component.id} onClick={() => onSelect(component.id)}>
                {title(component)}
              </button>
            </li>
          ))}
        </ul>
      </aside>
      <section className="builder-canvas page-canvas" aria-label="页面画布">
        <div className="panel-head">
          <b>页面画布</b>
          <span>{entries.length} 个组件</span>
        </div>
        <div className="builder-breakpoints">
          {(Object.keys(viewports) as Viewport[]).map((name) => (
            <button
              type="button"
              key={name}
              className={viewport === name ? 'active' : ''}
              onClick={() => setViewport(name)}
            >
              {viewports[name]}
            </button>
          ))}
          <button type="button" aria-label="撤销" disabled={!canUndo} onClick={undo}>
            <Undo2 size={15} />
          </button>
          <button type="button" aria-label="重做" disabled={!canRedo} onClick={redo}>
            <Redo2 size={15} />
          </button>
        </div>
        {selectedEntry && containers.length > 0 && (
          <label>
            移动到
            <select
              aria-label="移动到"
              value={selectedEntry.parent ?? ''}
              onChange={(event) =>
                change(
                  moveComponent(schema.components, selectedEntry.component.id, event.target.value || null),
                  selectedEntry.component.id,
                )
              }
            >
              <option value="">页面根级</option>
              {containers
                .filter(({ component }) => canPlace(schema.components, selectedEntry.component, component.id))
                .map(({ component }) => (
                  <option value={component.id} key={component.id}>
                    {title(component)}
                  </option>
                ))}
            </select>
          </label>
        )}
        {items(schema.components, null, schema.layout)}
      </section>
    </div>
  );
}
