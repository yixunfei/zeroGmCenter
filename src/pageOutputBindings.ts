import type { PageComponent } from './pageSchema';
import { componentEntries } from './pageTree';

export function pageOutputBindingsError(components: PageComponent[]) {
  const entries = componentEntries(components);
  const byId = new Map(entries.map(({ component }) => [component.id, component]));
  const visited = new Set<string>();
  const visiting = new Set<string>();
  function visit(component: PageComponent) {
    if (visited.has(component.id)) return;
    const label = component.title || component.id;
    if (visiting.has(component.id)) throw new Error(`组件参数包含循环依赖（${label}）`);
    visiting.add(component.id);
    const columns = component.outputColumns;
    if (
      columns &&
      (component.type !== 'table' ||
        component.dataSource?.type !== 'query' ||
        !columns.length ||
        new Set(columns).size !== columns.length ||
        columns.some((key) => !component.columns?.some((column) => column.key === key)))
    )
      throw new Error(`组件输出需要选择表格中显示的查询字段（${label}）`);
    const source = component.dataSource;
    const parameters = Object.values(source?.params ?? {});
    if (
      parameters.some((binding) => binding.source === 'output') &&
      (component.type !== 'form' || source?.type !== 'command')
    )
      throw new Error(`只有命令表单可将行输出作为操作参数（${label}）`);
    for (const binding of [...Object.values(source?.queryFilters ?? {}), ...parameters]) {
      if (binding.source !== 'output') continue;
      const producer = binding.componentId && byId.get(binding.componentId);
      if (!producer || !binding.key || !producer.outputColumns?.includes(binding.key))
        throw new Error(`组件参数引用了不可用的输出（${label}）`);
      visit(producer);
    }
    visiting.delete(component.id);
    visited.add(component.id);
  }
  try {
    entries.forEach(({ component }) => visit(component));
  } catch (failure) {
    return (failure as Error).message;
  }
}
