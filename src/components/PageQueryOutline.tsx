import { useState } from 'react';
import type { ReadResult } from '../dataPlatform/types';
import type { PageComponent } from '../pageSchema';
import { outlineText, outlineTree, outlineValue, type OutlineNode, type PageOutlineConfig } from '../pageOutline';

function TreeBranch({ node }: { node: OutlineNode }) {
  const [open, setOpen] = useState(false);
  if (!node.children.length) return <li>{node.label}</li>;
  return (
    <li>
      <details onToggle={(event) => setOpen(event.currentTarget.open)}>
        <summary>{node.label}</summary>
        {open && (
          <ul>
            {node.children.map((child) => (
              <TreeBranch key={child.id} node={child} />
            ))}
          </ul>
        )}
      </details>
    </li>
  );
}

function OutlineRows({ rows, config }: { rows: ReadResult['rows']; config: PageOutlineConfig }) {
  if (config.mode === 'timeline')
    return (
      <ol className="page-outline-timeline">
        {rows.map((row, index) => (
          <li key={index}>
            <span className="muted">{outlineText(outlineValue(row, config.time)) || '—'}</span>
            <span>{outlineText(outlineValue(row, config.label)) || '—'}</span>
          </li>
        ))}
      </ol>
    );
  const tree = outlineTree(rows, config);
  if ('error' in tree) return <p role="alert">{tree.error}</p>;
  return (
    <>
      {tree.detached && <p className="muted">当前结果缺少部分父节点，相关分支单独显示。</p>}
      <ul className="page-outline-tree">
        {tree.roots.map((root) => (
          <TreeBranch key={root.id} node={root} />
        ))}
      </ul>
    </>
  );
}

export function PageQueryOutline({
  component,
  result,
  preview,
  refresh,
}: {
  component: PageComponent;
  result?: ReadResult;
  preview: boolean;
  refresh: () => void;
}) {
  const title = component.title || '查询时间线和树';
  return (
    <section className="panel dynamic-component" aria-label={title}>
      <div className="panel-head">
        <h3>{title}</h3>
        {component.refreshable && !preview && (
          <button type="button" className="outline" onClick={refresh}>
            刷新
          </button>
        )}
      </div>
      {result?.rows.length && component.outline ? (
        <OutlineRows rows={result.rows} config={component.outline} />
      ) : (
        <p className="muted">{preview ? '发布后按所选字段组织查询结果' : '暂无符合条件的记录'}</p>
      )}
    </section>
  );
}
