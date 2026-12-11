import { Plus, X } from 'lucide-react';
import type { ConditionGroup, DataField } from '../types';
import { FilterEditor } from '../components/FilterEditor';
import {
  groupFilters,
  groupLogicLabels,
  MAX_FILTER_DEPTH,
  MAX_FILTERS,
  nestedScopeChoices,
  sameArrayPath,
  selectableFilterFields,
} from '../components/filterGroups';

function groupCount(group: ConditionGroup): number {
  return 1 + (group.groups ?? []).reduce((sum, child) => sum + groupCount(child), 0);
}

function newGroup(first: DataField, nested = false): ConditionGroup {
  return {
    logic: nested ? 'NESTED_AND' : 'OR',
    filters: [{ field: first.name, operator: 'EQ', value: '' }],
    ...(nested ? { nestedScopeField: first.name } : {}),
  };
}

type GroupState = {
  fields: DataField[];
  remaining: number;
  canAddGroup: boolean;
};

export function ConditionGroupsEditor({
  fields,
  value,
  flatCount,
  onChange,
}: {
  fields: DataField[];
  value: ConditionGroup | null | undefined;
  flatCount: number;
  onChange: (value: ConditionGroup | null) => void;
}) {
  const choices = selectableFilterFields(fields);
  const remaining = MAX_FILTERS - flatCount - groupFilters(value).length;
  if (!value) {
    const first = choices.find((field) => !field.filterOnly);
    const [array] = nestedScopeChoices(choices, []);
    return (
      <div className="dq-condition-actions">
        {first && <AddGroup label="添加条件组" disabled={remaining < 1} onClick={() => onChange(newGroup(first))} />}
        {array && (
          <AddGroup label="添加同元素条件组" disabled={remaining < 1} onClick={() => onChange(newGroup(array, true))} />
        )}
      </div>
    );
  }
  return (
    <div>
      <p className="dp-help">普通筛选和整个条件组须同时满足。同元素组的条件在同一个数组元素内判断。</p>
      <GroupEditor
        state={{ fields: choices, remaining, canAddGroup: groupCount(value) < MAX_FILTERS }}
        group={value}
        parentScope={[]}
        path="1"
        depth={1}
        onChange={onChange}
      />
    </div>
  );
}

function GroupEditor({
  state,
  group,
  parentScope,
  path,
  depth,
  onChange,
}: {
  state: GroupState;
  group: ConditionGroup;
  parentScope: string[];
  path: string;
  depth: number;
  onChange: (value: ConditionGroup | null) => void;
}) {
  const filters = group.filters ?? [];
  const children = group.groups ?? [];
  const nested = group.logic === 'NESTED_AND' || group.logic === 'NESTED_OR';
  const anchor = state.fields.find((field) => field.name === group.nestedScopeField);
  const scope = nested ? anchor?.nestedPaths : parentScope;
  const options = scope
    ? state.fields.filter((field) => (scope.length ? sameArrayPath(field.nestedPaths ?? [], scope) : !field.filterOnly))
    : [];
  const deeper = scope ? nestedScopeChoices(state.fields, scope) : [];
  function update(next: ConditionGroup) {
    onChange(next.filters?.length || next.groups?.length ? next : null);
  }
  function updateChild(index: number, next: ConditionGroup | null) {
    const groups = [...children];
    if (next) groups[index] = next;
    else groups.splice(index, 1);
    update({ ...group, groups });
  }
  function addChild(child: ConditionGroup) {
    update({ ...group, groups: [...children, child] });
  }
  return (
    <fieldset className="dp-filter-editor">
      <legend>条件组 {path}</legend>
      <GroupControls
        group={group}
        nested={nested}
        path={path}
        anchors={nestedScopeChoices(state.fields, parentScope)}
        currentPath={anchor?.nestedPaths}
        onChange={update}
        onRemove={() => onChange(null)}
      />
      <FilterEditor
        allowRelativeTime
        fields={options}
        value={filters}
        onChange={(filters) => update({ ...group, filters })}
        label={`组 ${path} 条件`}
        addLabel="添加组内条件"
        maxConditions={filters.length + Math.max(0, state.remaining)}
      />
      {children.map((child, index) => (
        <GroupEditor
          key={index}
          state={state}
          group={child}
          parentScope={scope ?? []}
          path={`${path}.${index + 1}`}
          depth={depth + 1}
          onChange={(next) => updateChild(index, next)}
        />
      ))}
      {depth < MAX_FILTER_DEPTH && (
        <div className="dq-condition-actions">
          {options[0] && (
            <AddGroup
              label="添加子条件组"
              disabled={state.remaining < 1 || !state.canAddGroup}
              onClick={() => addChild(newGroup(options[0]))}
            />
          )}
          {deeper[0] && (
            <AddGroup
              label="添加同元素子条件组"
              disabled={state.remaining < 1 || !state.canAddGroup}
              onClick={() => addChild(newGroup(deeper[0], true))}
            />
          )}
        </div>
      )}
    </fieldset>
  );
}

function GroupControls({
  group,
  nested,
  path,
  anchors,
  currentPath,
  onChange,
  onRemove,
}: {
  group: ConditionGroup;
  nested: boolean;
  path: string;
  anchors: DataField[];
  currentPath?: string[];
  onChange: (next: ConditionGroup) => void;
  onRemove: () => void;
}) {
  const current = anchors.find((field) => currentPath && sameArrayPath(field.nestedPaths ?? [], currentPath));
  const logics = nested ? (['NESTED_AND', 'NESTED_OR'] as const) : (['AND', 'OR'] as const);
  return (
    <div className="dq-condition-controls">
      <select
        aria-label={`条件组 ${path} 匹配方式`}
        value={group.logic}
        onChange={(event) => onChange({ ...group, logic: event.target.value as ConditionGroup['logic'] })}
      >
        {logics.map((logic) => (
          <option value={logic} key={logic}>
            {groupLogicLabels[logic]}
          </option>
        ))}
      </select>
      {nested && (
        <select
          aria-label={`条件组 ${path} 嵌套数组`}
          value={current?.name ?? group.nestedScopeField}
          onChange={(event) => {
            const next = anchors.find((field) => field.name === event.target.value);
            if (next) onChange({ ...newGroup(next, true), logic: group.logic });
          }}
        >
          {!current && <option value={group.nestedScopeField}>{group.nestedScopeField}</option>}
          {anchors.map((field) => (
            <option value={field.name} key={field.name}>
              {field.nestedPaths?.slice(-1)[0]}
            </option>
          ))}
        </select>
      )}
      <button type="button" aria-label={`移除条件组 ${path}`} onClick={onRemove}>
        <X size={16} />
      </button>
    </div>
  );
}

function AddGroup({ label, disabled, onClick }: { label: string; disabled: boolean; onClick: () => void }) {
  return (
    <button type="button" className="dp-add" disabled={disabled} onClick={onClick}>
      <Plus size={14} /> {label}
    </button>
  );
}
