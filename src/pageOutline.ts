export type PageOutlineConfig =
  | { mode: 'timeline'; label: string; time: string }
  | { mode: 'tree'; label: string; id: string; parent: string };

export type OutlineNode = { id: string; label: string; children: OutlineNode[] };
type Row = Record<string, unknown>;

export function outlineKeys(config: PageOutlineConfig) {
  return new Set(config.mode === 'tree' ? [config.label, config.id, config.parent] : [config.label, config.time]);
}

export function outlineDefaults(mode: PageOutlineConfig['mode'], keys: string[]): PageOutlineConfig {
  const [first = '', second = '', third = first] = keys;
  return mode === 'tree' ? { mode, label: third, id: first, parent: second } : { mode, label: first, time: second };
}

export function outlineValue(row: Row, key: string) {
  return Object.prototype.hasOwnProperty.call(row, key) ? row[key] : undefined;
}

export function outlineText(value: unknown) {
  return value != null && ['string', 'number', 'boolean'].includes(typeof value) ? String(value) : '';
}

function outlineId(value: unknown) {
  if (typeof value === 'string' && value.trim()) return value;
  if (typeof value === 'number' && Number.isSafeInteger(value)) return String(value);
}

export function outlineTree(rows: Row[], config: Extract<PageOutlineConfig, { mode: 'tree' }>) {
  const nodes = new Map<string, { node: OutlineNode; parent?: string }>();
  for (const row of rows) {
    const id = outlineId(outlineValue(row, config.id));
    const rawParent = outlineValue(row, config.parent);
    const parent = outlineId(rawParent);
    if (id === undefined || nodes.has(id) || (rawParent != null && rawParent !== '' && parent === undefined))
      return { error: '查询树需要有效且唯一的节点标识和父节点标识' } as const;
    const label = outlineText(outlineValue(row, config.label)) || '—';
    nodes.set(id, { node: { id, label, children: [] }, parent });
  }

  const roots: OutlineNode[] = [];
  let detached = false;
  for (const { node, parent } of nodes.values()) {
    const entry = parent === undefined ? undefined : nodes.get(parent);
    if (entry) entry.node.children.push(node);
    else {
      roots.push(node);
      detached ||= parent !== undefined;
    }
  }

  const pending = [...roots];
  let count = 0;
  while (pending.length) {
    const node = pending.pop()!;
    count++;
    for (const child of node.children) pending.push(child);
  }
  if (count !== nodes.size) return { error: '查询树包含循环依赖' } as const;
  return { roots, detached } as const;
}
