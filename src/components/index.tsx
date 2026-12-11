import type { ReactNode } from 'react';
export function QueryPage({
  title,
  description,
  toolbar,
  children,
}: {
  title: string;
  description: string;
  toolbar?: ReactNode;
  children: ReactNode;
}) {
  return (
    <>
      <div className="page-title">
        <div>
          <h1>{title}</h1>
          <p>{description}</p>
        </div>
        {toolbar}
      </div>
      {children}
    </>
  );
}
export function DataTable({ children }: { children: ReactNode }) {
  return (
    <div className="panel table-panel">
      <div className="table-scroll">{children}</div>
    </div>
  );
}
export function FormDrawer({ title, children, actions }: { title: string; children: ReactNode; actions?: ReactNode }) {
  return (
    <section className="drawer" aria-label={title}>
      <h2>{title}</h2>
      {children}
      {actions && <div className="drawer-actions">{actions}</div>}
    </section>
  );
}
export function ConfirmDangerAction({ label = '确认危险操作', onConfirm }: { label?: string; onConfirm: () => void }) {
  return (
    <button
      className="danger"
      onClick={() => {
        if (window.confirm('此操作不可撤销，确定继续吗？')) onConfirm();
      }}
    >
      {label}
    </button>
  );
}
