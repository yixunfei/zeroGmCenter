import type { OperationDefinition, OperationKind } from '../types/operations';

export const operationDefinitions: Record<OperationKind, OperationDefinition> = {
  mails: {
    kind: 'mails',
    title: '邮件管理',
    description: '预览目标后发送可审计的运营邮件',
    dangerous: true,
    defaults: { targetScope: 'ALL' },
    fields: [
      { key: 'title', label: '邮件标题', type: 'text', required: true, placeholder: '例如：版本更新福利' },
      { key: 'targetScope', label: '目标范围', type: 'select', required: true, options: ['ALL', 'REGION', 'PLAYER'] },
      { key: 'region', label: '目标分区', type: 'text', required: true, placeholder: '例如 asia-1' },
      { key: 'playerIds', label: '玩家 ID（每行一个）', type: 'textarea', required: true, placeholder: '10002841' },
      { key: 'content', label: '邮件内容', type: 'textarea', required: true, placeholder: '请输入邮件内容' },
      { key: 'reward', label: '奖励（JSON）', type: 'json', placeholder: '{"itemId":"gift-box","quantity":1}' },
      {
        key: 'saveAsDraft',
        label: '保存为草稿',
        type: 'select',
        options: ['false', 'true'],
        help: '选择 true 时提交会保留为草稿',
      },
      { key: 'timezone', label: '发送时区', type: 'text', placeholder: '例如 Asia/Shanghai' },
      { key: 'scheduledLocalAt', label: '定时发送时间', type: 'datetime-local', placeholder: '可选' },
    ],
  },
  announcements: {
    kind: 'announcements',
    title: '公告管理',
    description: '创建公告并在发布前检查影响范围',
    dangerous: true,
    defaults: { region: 'ALL', action: 'PUBLISH' },
    fields: [
      { key: 'title', label: '公告标题', type: 'text', required: true, placeholder: '例如：系统维护通知' },
      { key: 'region', label: '目标区域', type: 'text', required: true, placeholder: 'ALL 或 asia-1' },
      { key: 'content', label: '公告内容', type: 'textarea', required: true, placeholder: '请输入公告内容' },
      { key: 'publishAt', label: '计划发布时间（UTC）', type: 'datetime-local' },
      { key: 'expireAt', label: '计划失效时间（UTC）', type: 'datetime-local' },
      { key: 'action', label: '公告操作', type: 'select', required: true, options: ['PUBLISH', 'UNPUBLISH'] },
    ],
  },
  'redeem-codes': {
    kind: 'redeem-codes',
    title: '兑换码管理',
    description: '批量生成兑换码并核对奖励与数量',
    dangerous: true,
    defaults: { quantity: 1 },
    fields: [
      { key: 'batchName', label: '批次名称', type: 'text', required: true, placeholder: '例如：夏日活动' },
      { key: 'quantity', label: '生成数量', type: 'number', required: true, placeholder: '1' },
      { key: 'reward', label: '奖励描述', type: 'text', required: true, placeholder: '例如：金币 1000' },
      { key: 'expiresAt', label: '过期时间', type: 'text', placeholder: '2026-10-01T00:00:00Z' },
    ],
  },
  regions: {
    kind: 'regions',
    title: '分区管理',
    description: '调整分区状态前检查在线玩家与远程节点',
    dangerous: true,
    defaults: { status: 'ONLINE' },
    fields: [
      { key: 'name', label: '分区名称', type: 'text', required: true, placeholder: '例如：亚服-03' },
      { key: 'region', label: '节点区域', type: 'text', required: true, placeholder: 'Asia Pacific' },
      {
        key: 'status',
        label: '目标状态',
        type: 'select',
        required: true,
        options: ['ONLINE', 'MAINTENANCE', 'OFFLINE'],
      },
    ],
  },
  'data-mutations': {
    kind: 'data-mutations',
    title: '数据修改',
    description: '仅允许受控 mutation 类型，必须预览并确认',
    dangerous: true,
    defaults: {},
    fields: [
      {
        key: 'mutationType',
        label: '修改类型',
        type: 'select',
        required: true,
        options: ['GRANT_ITEM', 'GRANT_CURRENCY', 'SET_PLAYER_STATUS'],
      },
      {
        key: 'targetPlayerIds',
        label: '目标玩家 ID（JSON 数组）',
        type: 'json',
        required: true,
        placeholder: '["10002841"]',
      },
      {
        key: 'payload',
        label: '修改内容（JSON）',
        type: 'json',
        required: true,
        placeholder: '{"itemId":"sword-1","quantity":1}',
      },
      { key: 'reason', label: '操作原因', type: 'textarea', required: true, placeholder: '例如：客服补发' },
    ],
  },
};

export function announcementRequest(values: Record<string, unknown>) {
  const { publishAt, expireAt, ...body } = values;
  if (!publishAt && !expireAt) return body;
  const utc = (time: unknown) =>
    typeof time === 'string' && time ? `${time}${time.length === 16 ? ':00' : ''}Z` : undefined;
  return { ...body, schedule: { publishAt: utc(publishAt), expireAt: utc(expireAt) } };
}

export function mailRequest(values: Record<string, unknown>, timezone: string) {
  const { region, playerIds, ...body } = values;
  if (body.targetScope === 'REGION') body.region = region;
  if (body.targetScope === 'PLAYER') {
    const entries = typeof playerIds === 'string' ? playerIds.split(/\r?\n/) : [];
    body.playerIds = entries.map((id) => id.trim()).filter(Boolean);
  }
  if (body.scheduledLocalAt) body.timezone = timezone;
  return body;
}
