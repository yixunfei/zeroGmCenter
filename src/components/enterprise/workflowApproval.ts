export type WorkflowApprovalDraft = {
  approvals: number;
  approversText: string;
  escalationSeconds: string;
  escalationRole: string;
};

export const EMPTY_APPROVAL: WorkflowApprovalDraft = {
  approvals: 1,
  approversText: '',
  escalationSeconds: '',
  escalationRole: '',
};

export function approvalSettings(draft: WorkflowApprovalDraft) {
  const names = draft.approversText
    .split(/[,，;；\n]/u)
    .map((name) => name.trim())
    .filter(Boolean);
  if (names.length > 10 || names.some((name) => name.length > 100 || /\p{Cc}/u.test(name)))
    throw new Error('初始审批人最多 10 位，每位用户名不超过 100 个字符');
  if (new Set(names).size !== names.length) throw new Error('初始审批人不能重复');
  if (
    !Number.isInteger(draft.approvals) ||
    draft.approvals < 1 ||
    draft.approvals > 10 ||
    (names.length > 0 && draft.approvals > names.length)
  )
    throw new Error('所需人数不能超过已指派审批人数');
  const role = draft.escalationRole.trim(),
    seconds = draft.escalationSeconds.trim();
  if (Boolean(role) !== Boolean(seconds) || (role && (role.length > 80 || /[\s\p{Cc}]/u.test(role))))
    throw new Error('请同时填写升级等待秒数和有效角色标识，或将两项清空');
  if (seconds && (!/^[1-9][0-9]{0,6}$/u.test(seconds) || Number(seconds) > 2592000))
    throw new Error('升级等待秒数须为 1 至 2592000 的整数');
  if (seconds && names.length === 0) throw new Error('配置升级前请填写初始审批人');
  return {
    approvalsRequired: draft.approvals,
    ...(names.length ? { approvers: names } : {}),
    ...(seconds ? { escalateAfterSeconds: Number(seconds), escalateToRole: role } : {}),
  };
}
