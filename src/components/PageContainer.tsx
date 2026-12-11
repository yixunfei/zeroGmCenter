import { useId, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';
import type { PageComponent, PageContainerMode, PageSplitWidth } from '../pageSchema';
import './pageBuilder.css';

type Props = {
  title?: string;
  mode?: PageContainerMode;
  splitWidth?: PageSplitWidth;
  children: PageComponent[];
  render: (items: PageComponent[]) => ReactNode;
};

export function PageContainer({ title, mode = 'grid', splitWidth = 'equal', children, render }: Props) {
  const label = title || '容器';
  return (
    <section className="panel dynamic-component" aria-label={label}>
      {title && <h3>{title}</h3>}
      {mode === 'grid' && render(children)}
      {mode === 'cards' && <div className="page-container-cards">{render(children)}</div>}
      {mode === 'split' &&
        (children.length > 1 ? (
          <div className="page-container-split" data-width={splitWidth}>
            <div role="group" aria-label="左栏">
              {render(children.slice(0, 1))}
            </div>
            <div role="group" aria-label="右栏">
              {render(children.slice(1))}
            </div>
          </div>
        ) : (
          render(children)
        ))}
      {(mode === 'tabs' || mode === 'steps') && (
        <PagePanels label={label} mode={mode} items={children} render={render} />
      )}
      {mode === 'accordion' &&
        children.map((item) => (
          <PageDisclosure key={item.id} label={item.title || item.id} render={() => render([item])} />
        ))}
      {(mode === 'dialog' || mode === 'drawer') && (
        <PageOverlay label={label} drawer={mode === 'drawer'} render={() => render(children)} />
      )}
    </section>
  );
}

function PagePanels({
  label,
  mode,
  items,
  render,
}: {
  label: string;
  mode: 'tabs' | 'steps';
  items: PageComponent[];
  render: Props['render'];
}) {
  const [selection, setSelection] = useState<string>();
  const id = useId();
  const tabs = useRef<(HTMLButtonElement | null)[]>([]);
  if (!items.length) return null;
  const index = Math.max(
    0,
    items.findIndex((item) => item.id === selection),
  );
  const active = items[index];
  const title = active.title || active.id;
  function keyboard(event: KeyboardEvent) {
    const keys: Record<string, number> = {
      ArrowRight: (index + 1) % items.length,
      ArrowLeft: (index + items.length - 1) % items.length,
      Home: 0,
      End: items.length - 1,
    };
    if (!Object.prototype.hasOwnProperty.call(keys, event.key)) return;
    event.preventDefault();
    const next = keys[event.key];
    setSelection(items[next].id);
    tabs.current[next]?.focus();
  }

  if (mode === 'steps')
    return (
      <div className="page-container-panels">
        <ol className="page-container-steps" aria-label={label}>
          {items.map((item, current) => (
            <li key={item.id} aria-current={current === index ? 'step' : undefined}>
              {item.title || item.id}
            </li>
          ))}
        </ol>
        <section aria-label={title}>{render([active])}</section>
        <div className="toolbar">
          <button
            type="button"
            className="outline"
            disabled={index === 0}
            onClick={() => setSelection(items[index - 1].id)}
          >
            上一步
          </button>
          <button
            type="button"
            className="outline"
            disabled={index === items.length - 1}
            onClick={() => setSelection(items[index + 1].id)}
          >
            下一步
          </button>
        </div>
      </div>
    );

  return (
    <div className="page-container-panels">
      <div className="page-container-tabs" role="tablist" aria-label={label} onKeyDown={keyboard}>
        {items.map((item, current) => (
          <button
            type="button"
            role="tab"
            key={item.id}
            id={`${id}-tab-${current}`}
            ref={(node) => {
              tabs.current[current] = node;
            }}
            aria-selected={current === index}
            aria-controls={`${id}-panel-${current}`}
            tabIndex={current === index ? 0 : -1}
            onClick={() => setSelection(item.id)}
          >
            {item.title || item.id}
          </button>
        ))}
      </div>
      {items.map((item, current) => (
        <div
          role="tabpanel"
          key={item.id}
          id={`${id}-panel-${current}`}
          aria-labelledby={`${id}-tab-${current}`}
          hidden={current !== index}
        >
          {current === index && render([active])}
        </div>
      ))}
    </div>
  );
}

function PageDisclosure({ label, render }: { label: string; render: () => ReactNode }) {
  const [open, setOpen] = useState(false);
  return (
    <details className="page-container-disclosure" onToggle={(event) => setOpen(event.currentTarget.open)}>
      <summary>{label}</summary>
      {open && render()}
    </details>
  );
}

function PageOverlay({ label, drawer, render }: { label: string; drawer: boolean; render: () => ReactNode }) {
  const [open, setOpen] = useState(false);
  const dialog = useRef<HTMLDialogElement>(null);
  const id = useId();
  return (
    <>
      <button
        type="button"
        className="outline"
        aria-haspopup="dialog"
        onClick={() => {
          dialog.current?.showModal();
          setOpen(true);
        }}
      >
        打开{label}
      </button>
      <dialog
        ref={dialog}
        className={`page-container-dialog${drawer ? ' page-container-drawer' : ''}`}
        aria-labelledby={id}
        onClose={() => setOpen(false)}
      >
        <div className="panel-head">
          <h3 id={id}>{label}</h3>
          <button type="button" className="outline" onClick={() => dialog.current?.close()}>
            关闭
          </button>
        </div>
        {open && render()}
      </dialog>
    </>
  );
}
