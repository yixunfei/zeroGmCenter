import { GenerationFields, RewardFields, ValidityFields } from './BatchFormFields';
import { useBatchDraft } from './useBatchDraft';
import type { BatchPreview } from './types';

export function BatchForm({ reload, environmentName }: { reload: () => Promise<void>; environmentName?: string }) {
  const { form, set, preview, busy, csv, doPreview, create } = useBatchDraft(reload);
  const missingRewardVersion = form.scopeToEnvironment && (!form.rewardPackageKey.trim() || !form.rewardVersion.trim());
  return (
    <section className="panel config-form">
      <h3>创建兑换码批次</h3>
      <fieldset className="redeem-draft-fields" disabled={busy}>
        <GenerationFields form={form} set={set} />
        {environmentName && (
          <label className="checkbox-label">
            <input
              type="checkbox"
              checked={form.scopeToEnvironment}
              onChange={(event) => set('scopeToEnvironment', event.target.checked)}
            />
            绑定当前环境（{environmentName}）
          </label>
        )}
        {form.codeType === 'IMPORT' && (
          <label>
            CSV 文件
            <input
              type="file"
              accept=".csv,text/csv"
              onChange={(event) => {
                void csv.select(event.target.files?.[0]);
                event.target.value = '';
              }}
            />
            <small className="muted">
              {csv.reading
                ? '读取中…'
                : csv.filename
                  ? `${csv.filename} · ${csv.content.split(/\r?\n/).filter((line) => line.trim()).length} 行已读取`
                  : '上传后先预览重复码和格式错误'}
            </small>
          </label>
        )}
        <ValidityFields form={form} set={set} />
        <RewardFields form={form} set={set} />
        <div className="op-actions">
          <button
            className="outline"
            onClick={doPreview}
            disabled={
              csv.reading ||
              !form.batchName ||
              !form.reward ||
              missingRewardVersion ||
              (form.codeType === 'IMPORT' && !csv.content)
            }
          >
            预览规则
          </button>
          <button
            className="primary"
            onClick={create}
            disabled={busy || csv.reading || !preview || preview.valid === false}
          >
            {busy ? '创建中…' : form.codeType === 'IMPORT' ? '确认导入' : '确认创建'}
          </button>
        </div>
      </fieldset>
      {preview && <PreviewSummary preview={preview} />}
    </section>
  );
}

function PreviewSummary({ preview }: { preview: BatchPreview }) {
  return (
    <div className={`op-preview ${preview.valid === false ? 'invalid' : 'valid'}`}>
      <b>
        {preview.valid === false ? '预览未通过' : '预览通过'} · {preview.estimatedRisk} 风险
      </b>
      <span>
        类型：{preview.codeType} · 数量：{preview.quantity} · 长度：{preview.codeLength} · 最大使用：{preview.maxUses}{' '}
        次
      </span>
      <span>{preview.approvalRequired ? '将进入审批后生成' : '确认后立即生成'}</span>
      {!!preview.errors?.length && <span className="danger">{preview.errors.join('；')}</span>}
      {!!preview.sampleCodes?.length && <span>示例：{preview.sampleCodes.join('、')}</span>}
    </div>
  );
}
