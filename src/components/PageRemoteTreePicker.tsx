import { useId } from 'react';
import type { OutlineNode } from '../pageOutline';

function Branch({
  node,
  selected,
  disabled,
  choose,
}: {
  node: OutlineNode;
  selected: string;
  disabled: boolean;
  choose: (id: string) => void;
}) {
  const select = (
    <button
      className="outline"
      type="button"
      disabled={disabled}
      aria-pressed={selected === node.id}
      onClick={() => choose(node.id)}
    >
      {node.children.length ? `选择${node.label}` : node.label}
    </button>
  );
  if (!node.children.length) return <li>{select}</li>;
  return (
    <li>
      <details>
        <summary>{node.label}</summary>
        {select}
        <ul>
          {node.children.map((child) => (
            <Branch key={child.id} node={child} selected={selected} disabled={disabled} choose={choose} />
          ))}
        </ul>
      </details>
    </li>
  );
}

export function PageRemoteTreePicker({
  label,
  roots,
  detached,
  selected,
  disabled,
  choose,
}: {
  label: string;
  roots: OutlineNode[];
  detached: boolean;
  selected: string;
  disabled: boolean;
  choose: (id: string) => void;
}) {
  const heading = useId();
  const pending = [...roots];
  let chosenName;
  while (pending.length) {
    const node = pending.pop()!;
    if (node.id === selected) {
      chosenName = node.label;
      break;
    }
    pending.push(...node.children);
  }
  return (
    <div role="group" aria-labelledby={heading}>
      <span id={heading}>{label}</span>
      {selected && (
        <div className="toolbar">
          <span role="status">已选择 {chosenName ?? selected}</span>
          <button className="outline" type="button" disabled={disabled} onClick={() => choose('')}>
            清除选择
          </button>
        </div>
      )}
      {detached && <p className="muted">部分父节点未随当前结果返回，相关选项单独显示。</p>}
      {roots.length > 0 && (
        <ul className="page-outline-tree">
          {roots.map((root) => (
            <Branch key={root.id} node={root} selected={selected} disabled={disabled} choose={choose} />
          ))}
        </ul>
      )}
    </div>
  );
}
