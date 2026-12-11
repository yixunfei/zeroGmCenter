import type { ReactNode } from 'react';
import type { FilterGroup } from '../types';
import { groupLogicLabels } from './filterGroups';

export function ConditionGroupSummary<T>({
  group,
  renderFilter,
}: {
  group: FilterGroup<T>;
  renderFilter: (filter: T) => ReactNode;
}) {
  return (
    <ul>
      <li>
        <b>
          {groupLogicLabels[group.logic]}
          {group.nestedScopeField && `（${group.nestedScopeField} 所在数组）`}
        </b>
        <ul>
          {group.filters?.map((filter, index) => (
            <li key={index}>{renderFilter(filter)}</li>
          ))}
          {group.groups?.map((child, index) => (
            <li key={index}>
              <ConditionGroupSummary group={child} renderFilter={renderFilter} />
            </li>
          ))}
        </ul>
      </li>
    </ul>
  );
}
