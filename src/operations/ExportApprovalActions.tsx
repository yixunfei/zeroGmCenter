import { useEffect, useRef, useState } from 'react';
import { Check, RefreshCw, X } from 'lucide-react';
import type { ApiError } from '../apiClient';
import { useAuth } from '../auth';
import { decideExportApproval, type ExportApprovalDetail, type ExportApprovalVerdict } from './exportApprovalsApi';

type Props = {
  detail: ExportApprovalDetail;
  onDecision: (verdict: ExportApprovalVerdict) => void;
  onBusy: (busy: boolean) => void;
  refresh: () => void;
};

const label = (verdict: ExportApprovalVerdict) => (verdict === 'approve' ? '通过' : '拒绝');

function failureMessage(cause: unknown): string {
  const status = (cause as ApiError | null)?.status;
  if (status === 409) return '申请已发生变化，请重新读取详情。';
  if (status === 503) return '审批裁决当前不可用。';
  if (status === 403) return '当前账号无法裁决此申请。';
  return '无法确认裁决结果，请重新读取详情。';
}

export function ExportApprovalActions({ detail, onDecision, onBusy, refresh }: Props) {
  const { user } = useAuth();
  const [confirmation, setConfirmation] = useState<ExportApprovalVerdict | null>(null);
  const [saving, setSaving] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  const mounted = useRef(false);
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  const approval = detail.approval;
  if (!user || approval?.decidable !== true || approval.state !== 'PENDING' || approval.pendingExpired !== false) {
    return null;
  }
  if (detail.owner === user.username) return <p className="warning">请由其他审批人处理此申请。</p>;
  const fingerprint = approval.fingerprint;
  if (typeof fingerprint !== 'string' || !/^[0-9a-f]{64}$/.test(fingerprint)) {
    return <p className="warning">审批指纹缺失或无效，无法裁决。</p>;
  }

  const confirm = async () => {
    if (!confirmation || saving) return;
    setSaving(true);
    onBusy(true);
    try {
      await decideExportApproval(detail.id, confirmation, fingerprint);
      if (mounted.current) onDecision(confirmation);
    } catch (cause) {
      if (mounted.current) setFailure(failureMessage(cause));
    } finally {
      if (mounted.current) {
        setSaving(false);
        onBusy(false);
      }
    }
  };

  if (failure) {
    return (
      <div className="op-actions">
        <p className="warning" role="alert">
          {failure}
        </p>
        <button className="outline" onClick={refresh}>
          <RefreshCw size={16} /> 重新读取详情
        </button>
      </div>
    );
  }
  if (confirmation) {
    return (
      <div className="op-actions">
        <p>
          确认{label(confirmation)}「{detail.name || `任务 #${detail.id}`}」？
        </p>
        <button className="outline" disabled={saving} onClick={() => setConfirmation(null)}>
          取消
        </button>
        <button className={confirmation === 'approve' ? 'primary' : 'danger'} disabled={saving} onClick={confirm}>
          {saving ? '正在提交…' : `确认${label(confirmation)}`}
        </button>
      </div>
    );
  }
  return (
    <div className="op-actions">
      <button className="danger" onClick={() => setConfirmation('reject')}>
        <X size={16} /> 拒绝
      </button>
      <button className="primary" onClick={() => setConfirmation('approve')}>
        <Check size={16} /> 通过
      </button>
    </div>
  );
}
