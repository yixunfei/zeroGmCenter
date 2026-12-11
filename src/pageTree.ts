import type { PageAssetReference, PageComponent, PageSchema } from './pageSchema';
import { pageOutputBindingsError } from './pageOutputBindings';

export const MAX_PAGE_COMPONENTS = 50;
export const MAX_PAGE_DEPTH = 5;
export const MAX_PAGE_CONFIG_LENGTH = 8000;

export type ComponentEntry = {
  component: PageComponent;
  parent: string | null;
  index: number;
  depth: number;
};

export function componentEntries(
  components: PageComponent[],
  parent: string | null = null,
  depth = 1,
): ComponentEntry[] {
  return components.flatMap((component, index) => [
    { component, parent, index, depth },
    ...componentEntries(component.children ?? [], component.id, depth + 1),
  ]);
}

function updateChildren(
  components: PageComponent[],
  parent: string | null,
  update: (items: PageComponent[]) => PageComponent[],
): PageComponent[] {
  if (parent === null) return update(components);
  return components.map((component) => {
    if (component.id === parent) return { ...component, children: update(component.children ?? []) };
    return component.children?.length
      ? { ...component, children: updateChildren(component.children, parent, update) }
      : component;
  });
}

export function updateComponent(components: PageComponent[], id: string, next: PageComponent | null): PageComponent[] {
  return components.flatMap((component) => {
    if (component.id === id) return next ? [next] : [];
    return [
      component.children?.length
        ? { ...component, children: updateComponent(component.children, id, next) }
        : component,
    ];
  });
}

export function canPlace(components: PageComponent[], component: PageComponent, parent: string | null): boolean {
  const branch = componentEntries([component]);
  if (parent === null) return branch.every(({ depth }) => depth <= MAX_PAGE_DEPTH);
  if (branch.some(({ component: item }) => item.id === parent)) return false;
  const target = componentEntries(components).find((entry) => entry.component.id === parent);
  return (
    !!target &&
    target.component.type === 'container' &&
    branch.every(({ depth }) => depth + target.depth <= MAX_PAGE_DEPTH)
  );
}

export function insertComponent(
  components: PageComponent[],
  component: PageComponent,
  parent: string | null,
  index?: number,
): PageComponent[] {
  return updateChildren(components, parent, (children) => {
    const offset = index ?? children.length;
    return [...children.slice(0, offset), component, ...children.slice(offset)];
  });
}

export function moveComponent(
  components: PageComponent[],
  id: string,
  parent: string | null,
  index?: number,
): PageComponent[] {
  const entry = componentEntries(components).find(({ component }) => component.id === id);
  if (!entry || !canPlace(components, entry.component, parent)) return components;
  return insertComponent(updateComponent(components, id, null), entry.component, parent, index);
}

export function cloneComponent(component: PageComponent): PageComponent {
  return cloneComponents([component])[0];
}

function cloneComponents(components: PageComponent[], replacement?: string): PageComponent[] {
  const ids = new Map(
    componentEntries(components).map(({ component }) => [component.id, `${component.type}-${crypto.randomUUID()}`]),
  );
  if (replacement && components.length === 1) ids.set(components[0].id, replacement);
  function remap<T extends { source: string; componentId?: string }>(bindings: Record<string, T>) {
    return Object.fromEntries(
      Object.entries(bindings).map(([key, binding]) => [
        key,
        binding.source === 'output' && binding.componentId
          ? { ...binding, componentId: ids.get(binding.componentId) ?? binding.componentId }
          : binding,
      ]),
    );
  }
  function clone(component: PageComponent): PageComponent {
    const source = component.dataSource;
    return {
      ...component,
      id: ids.get(component.id)!,
      ...(source &&
        (source.queryFilters || source.params) && {
          dataSource: {
            ...source,
            ...(source.queryFilters && { queryFilters: remap(source.queryFilters) }),
            ...(source.params && { params: remap(source.params) }),
          },
        }),
      children: component.children?.map(clone),
    };
  }
  return components.map(clone);
}

export function applyPageAsset(
  schema: PageSchema,
  content: PageSchema,
  kind: 'PAGE' | 'FRAGMENT' | 'COMPONENT',
  reference: PageAssetReference | undefined,
  target?: string,
): PageSchema {
  const roots = cloneComponents(content.components, kind === 'COMPONENT' ? target : undefined);
  if (kind === 'PAGE') return { ...content, sourceAsset: reference, components: roots };
  const item =
    kind === 'COMPONENT' && roots.length === 1
      ? { ...roots[0], sourceAsset: reference }
      : {
          id: `container-${crypto.randomUUID()}`,
          type: 'container' as const,
          title: content.description || '片段',
          childLayout: content.layout,
          children: roots,
          sourceAsset: reference,
        };
  const replacing =
    target === undefined
      ? undefined
      : componentEntries(schema.components).find(({ component }) => component.id === target);
  if (target !== undefined && !replacing) throw new Error('待更新的组件已不存在');
  const remaining =
    componentEntries(schema.components).length - (replacing ? componentEntries([replacing.component]).length : 0);
  if (
    remaining + componentEntries([item]).length > MAX_PAGE_COMPONENTS ||
    !canPlace(schema.components, item, replacing?.parent ?? null)
  )
    throw new Error('模板组件超过页面数量或嵌套深度限制');
  const next = {
    ...schema,
    components: replacing
      ? updateComponent(schema.components, replacing.component.id, { ...item, id: replacing.component.id })
      : insertComponent(schema.components, item, null),
  };
  const error = pageOutputBindingsError(next.components);
  if (error) throw new Error(error);
  return next;
}
