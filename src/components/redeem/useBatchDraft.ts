import { useEffect, useRef, useState } from 'react';
import { apiClient } from '../../apiClient';
import { useNotice } from '../../notifications';
import { resourceRequest } from '../enterprise/useResourceList';
import { redeemBatchPayload } from '../redeemBatch';
import { initialDraft, type BatchPreview, type SetDraftField } from './types';
import { useCsvImport } from './useCsvImport';

export function useBatchDraft(onCreated: () => Promise<void>) {
  const notice = useNotice();
  const [form, setForm] = useState(initialDraft);
  const [preview, setPreview] = useState<BatchPreview | null>(null);
  const [busy, setBusy] = useState(false);
  const revision = useRef(0);
  const submitting = useRef(false);
  const request = useRef({ signature: '', key: '' });
  useEffect(
    () => () => {
      revision.current += 1;
    },
    [],
  );
  const invalidate = () => {
    revision.current += 1;
    setPreview(null);
  };
  const csv = useCsvImport(invalidate);
  const set: SetDraftField = (key, value) => {
    invalidate();
    setForm((current) => ({ ...current, [key]: value }));
  };
  const doPreview = async () => {
    if (csv.reading) return;
    const current = ++revision.current;
    setPreview(null);
    try {
      const metadata = redeemBatchPayload(form);
      const result =
        form.codeType === 'IMPORT'
          ? await resourceRequest<BatchPreview>('/api/redeem-codes/batches/import/preview', 'POST', {
              csv: csv.content,
              metadata,
            })
          : await resourceRequest<BatchPreview>('/api/redeem-codes/batches/preview', 'POST', metadata);
      if (current === revision.current) setPreview(result);
    } catch (failure) {
      if (current === revision.current) notice.error(failure, '预览失败');
    }
  };
  const create = async () => {
    if (submitting.current || csv.reading || !preview || preview.valid === false) return;
    submitting.current = true;
    setBusy(true);
    try {
      const importing = form.codeType === 'IMPORT';
      const metadata = redeemBatchPayload(form);
      const body = importing ? { csv: csv.content, metadata: { ...metadata, quantity: undefined } } : metadata;
      const path = `/api/redeem-codes/batches${importing ? '/import' : ''}`;
      const signature = JSON.stringify({ path, body });
      if (request.current.signature !== signature)
        request.current = { signature, key: `redeem-${crypto.randomUUID()}` };
      await apiClient(path, {
        method: 'POST',
        headers: { 'Idempotency-Key': request.current.key },
        body: JSON.stringify(body),
      });
      notice.success(importing ? 'CSV 兑换码已提交' : '兑换码批次已创建');
      request.current = { signature: '', key: '' };
      invalidate();
      setForm(initialDraft);
      csv.reset();
      await onCreated();
    } catch (failure) {
      notice.error(failure, '创建失败');
    } finally {
      submitting.current = false;
      setBusy(false);
    }
  };
  return { form, set, preview, busy, csv, doPreview, create };
}
