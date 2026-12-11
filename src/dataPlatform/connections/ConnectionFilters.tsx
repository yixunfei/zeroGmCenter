import { RotateCcw, Search } from 'lucide-react';
import { CONNECTORS, type ConnectorType } from '../types';
import {
  TEST_STATE_LABELS,
  emptyConnectionFilters,
  hasActiveFilters,
  type ConnectionFilterState,
  type TestState,
} from './connectionStatus';

export function ConnectionFilters({
  value,
  onChange,
  shown,
  total,
}: {
  value: ConnectionFilterState;
  onChange: (next: ConnectionFilterState) => void;
  shown: number;
  total: number;
}) {
  const type = value.databaseType;
  const enabled = value.enabled;
  const testState = value.testState;
  return (
    <div className="dp-connection-filters">
      <label className="dp-connection-search">
        <Search size={15} />
        <input
          aria-label="按名称搜索连接"
          maxLength={100}
          placeholder="按名称搜索"
          value={value.search}
          onChange={(event) => onChange({ ...value, search: event.target.value })}
        />
      </label>
      <select
        aria-label="筛选数据库类型"
        value={type}
        onChange={(event) =>
          onChange({ ...value, databaseType: event.target.value as ConnectionFilterState['databaseType'] })
        }
      >
        <option value="ALL">全部类型</option>
        {(Object.keys(CONNECTORS) as ConnectorType[]).map((item) => (
          <option key={item} value={item}>
            {CONNECTORS[item].label}
          </option>
        ))}
      </select>
      <select
        aria-label="筛选启用状态"
        value={enabled}
        onChange={(event) => onChange({ ...value, enabled: event.target.value as ConnectionFilterState['enabled'] })}
      >
        <option value="ALL">全部启用状态</option>
        <option value="ENABLED">已启用</option>
        <option value="DISABLED">已停用</option>
      </select>
      <select
        aria-label="筛选验证状态"
        value={testState}
        onChange={(event) =>
          onChange({ ...value, testState: event.target.value as ConnectionFilterState['testState'] })
        }
      >
        <option value="ALL">全部验证状态</option>
        {(Object.keys(TEST_STATE_LABELS) as TestState[]).map((item) => (
          <option key={item} value={item}>
            {TEST_STATE_LABELS[item]}
          </option>
        ))}
      </select>
      {hasActiveFilters(value) && (
        <button type="button" onClick={() => onChange(emptyConnectionFilters())}>
          <RotateCcw size={15} />
          清空筛选
        </button>
      )}
      <small className="dp-filter-count">
        {shown} / {total} 个连接
      </small>
    </div>
  );
}
