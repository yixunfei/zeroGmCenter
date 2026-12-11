import type { WorkflowApprovalDraft } from './workflowApproval';

export function WorkflowApprovalFields({
  value,
  change,
}: {
  value: WorkflowApprovalDraft;
  change: (changes: Partial<WorkflowApprovalDraft>) => void;
}) {
  return (
    <>
      <div className="inline-fields">
        <label>
          初始审批人
          <input
            aria-label="初始审批人"
            maxLength={1100}
            value={value.approversText}
            placeholder="用户名，用逗号分隔"
            onChange={(e) => change({ approversText: e.target.value })}
          />
        </label>
        <label>
          所需批准人数
          <input
            type="number"
            required
            min={1}
            max={10}
            value={value.approvals}
            onChange={(e) => change({ approvals: Number(e.target.value) })}
          />
        </label>
      </div>
      <p className="muted">最多 10 位；不填写时由当前有权审批者处理。升级策略需要先指派审批人。</p>
      <div className="inline-fields">
        <label>
          升级等待（秒）
          <input
            aria-label="升级等待（秒）"
            type="number"
            min={1}
            max={2592000}
            required={Boolean(value.escalationRole.trim())}
            value={value.escalationSeconds}
            onChange={(e) => change({ escalationSeconds: e.target.value })}
          />
        </label>
        <label>
          升级角色标识
          <input
            aria-label="升级角色标识"
            maxLength={80}
            placeholder="例如 ADMIN"
            required={Boolean(value.escalationSeconds)}
            value={value.escalationRole}
            onChange={(e) => change({ escalationRole: e.target.value })}
          />
        </label>
      </div>
      <p className="muted">
        两项留空则不升级。从节点激活起计时；到时增加该角色的合资格审批人，已有票数保留。硬到期优先，不会自动批准或发送通知。
      </p>
    </>
  );
}
