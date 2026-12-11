import type { ConditionGroup, DataField, Filter } from '../types';

export const groupLogicLabels = {
  AND: '满足全部',
  OR: '满足任一',
  NESTED_AND: '同一元素满足全部',
  NESTED_OR: '同一元素满足任一',
} as const;
export const MAX_FILTERS = 30;
export const MAX_FILTER_DEPTH = 4;

export function selectableFilterFields(fields: DataField[]) {
  return fields.filter((field) => !['OBJECT', 'ARRAY', 'UNKNOWN'].includes(field.type));
}

export function sameArrayPath(left: readonly string[], right: readonly string[]) {
  return left.length === right.length && left.every((path, index) => path === right[index]);
}

export function nestedScopeChoices(fields: DataField[], parent: readonly string[]) {
  const seen = new Set<string>();
  return fields.filter((field) => {
    const paths = field.nestedPaths;
    if (!field.filterOnly || !paths || paths.length <= parent.length || !parent.every((path, i) => path === paths[i]))
      return false;
    const key = JSON.stringify(paths);
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}

export function groupFilters(group: ConditionGroup | null | undefined): Filter[] {
  if (!group) return [];
  return [...(group.filters ?? []), ...(group.groups ?? []).flatMap(groupFilters)];
}
