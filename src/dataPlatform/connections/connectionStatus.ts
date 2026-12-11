import type { Connection, ConnectorType } from '../types';

/**
 * 连接验证状态的唯一真源推导。
 *
 * 依据后端 DataAccessService：真实资源读取验证（ENDPOINT）会把 lastTestSuccess 写为 true/false；
 * 仅配置验证（CONFIGURATION_ONLY，当前只有 HTTP 连接器返回）会把 lastTestSuccess 写为 null。
 * 因此可以从现有 DTO 字段三态忠实推导检查类别，不需要额外的后端字段或健康历史。
 */
export type TestState = 'NEVER' | 'PASSED' | 'FAILED' | 'CONFIG_ONLY';

export const TEST_STATE_LABELS: Record<TestState, string> = {
  NEVER: '未验证',
  PASSED: '验证通过',
  FAILED: '验证失败',
  CONFIG_ONLY: '配置已验证，待资源预览',
};

export function testStateOf(item: Connection): TestState {
  const api = item.settings.databaseType === 'HTTP_JSON';
  if (item.lastTestSuccess === true) return api ? 'CONFIG_ONLY' : 'PASSED';
  if (item.lastTestSuccess === false) return 'FAILED';
  if (api && item.lastTestedAt) return 'CONFIG_ONLY';
  return 'NEVER';
}

/** 卡片徽章：文本优先呈现停用，色调跟随最近一次验证结果，与既有展示语义一致。 */
export function badgeOf(item: Connection): { label: string; tone: string } {
  const state = testStateOf(item);
  const tone = state === 'FAILED' ? 'danger' : state === 'PASSED' ? 'success' : '';
  const label = !item.enabled ? '已停用' : stateBadgeLabel(state);
  return { label, tone };
}

function stateBadgeLabel(state: TestState): string {
  if (state === 'PASSED') return '最近验证通过';
  if (state === 'FAILED') return '验证失败';
  if (state === 'CONFIG_ONLY') return '配置已验证，待资源预览';
  return '待验证';
}

/** 最近检查说明行：真实检查时间 + 检查类别；从未检查时不编造时间。 */
export function checkMetaOf(item: Connection): string {
  const state = testStateOf(item);
  if (state === 'NEVER') return '尚未检查';
  const kind = state === 'CONFIG_ONLY' ? '配置验证' : '资源读取验证';
  return item.lastTestedAt ? `最近检查 ${formatCheckTime(item.lastTestedAt)} · ${kind}` : kind;
}

export function formatCheckTime(iso: string): string {
  return new Date(iso).toLocaleString();
}

export type ConnectionFilterState = {
  search: string;
  databaseType: ConnectorType | 'ALL';
  enabled: 'ALL' | 'ENABLED' | 'DISABLED';
  testState: TestState | 'ALL';
};

export const emptyConnectionFilters = (): ConnectionFilterState => ({
  search: '',
  databaseType: 'ALL',
  enabled: 'ALL',
  testState: 'ALL',
});

export function hasActiveFilters(filters: ConnectionFilterState): boolean {
  return (
    !!filters.search.trim() ||
    filters.databaseType !== 'ALL' ||
    filters.enabled !== 'ALL' ||
    filters.testState !== 'ALL'
  );
}

/** 名称按不区分大小写的子串匹配；类型、启用、验证状态分别独立生效。 */
export function filterConnections(items: Connection[], filters: ConnectionFilterState): Connection[] {
  const query = filters.search.trim().toLowerCase();
  return items.filter((item) => {
    if (query && !item.name.toLowerCase().includes(query)) return false;
    if (filters.databaseType !== 'ALL' && item.settings.databaseType !== filters.databaseType) return false;
    if (filters.enabled === 'ENABLED' && !item.enabled) return false;
    if (filters.enabled === 'DISABLED' && item.enabled) return false;
    if (filters.testState !== 'ALL' && testStateOf(item) !== filters.testState) return false;
    return true;
  });
}
