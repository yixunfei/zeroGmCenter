import { groupFilters } from '../components/filterGroups';
import type { Filter, PreviewRequest } from '../types';

const scalarOperators = new Set<Filter['operator']>(['EQ', 'NE', 'GT', 'GTE', 'LT', 'LTE']);

export function parameterFilters(definition: PreviewRequest): Filter[] {
  const counts = new Map<string, number>();
  for (const filter of [...definition.filters, ...groupFilters(definition.filterGroup)]) {
    counts.set(filter.field, (counts.get(filter.field) ?? 0) + 1);
  }
  return definition.filters.filter((filter) => scalarOperators.has(filter.operator) && counts.get(filter.field) === 1);
}
