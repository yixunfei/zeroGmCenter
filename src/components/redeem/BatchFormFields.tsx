import type { BatchDraft, SetDraftField } from './types';
type Props = { form: BatchDraft; set: SetDraftField };
export function GenerationFields({ form, set }: Props) {
  return (
    <>
      <label>
        批次名称
        <input
          required
          value={form.batchName}
          onChange={(e) => set('batchName', e.target.value)}
          placeholder="夏日活动"
        />
      </label>
      <label>
        兑换码类型
        <select value={form.codeType} onChange={(e) => set('codeType', e.target.value)}>
          <option value="RANDOM">批量随机码</option>
          <option value="FIXED">固定码</option>
          <option value="IMPORT">CSV 导入</option>
        </select>
      </label>
      <CodeFormatFields form={form} set={set} />
    </>
  );
}
export function CodeFormatFields({ form, set }: Props) {
  return (
    <>
      {form.codeType === 'FIXED' ? (
        <label>
          固定码
          <input
            required
            value={form.fixedCode}
            onChange={(e) => set('fixedCode', e.target.value)}
            placeholder="SUMMER2026"
          />
        </label>
      ) : (
        <>
          <div className="inline-fields">
            <label>
              生成数量
              <input
                type="number"
                min="1"
                max="10000"
                value={form.quantity}
                onChange={(e) => set('quantity', Number(e.target.value))}
              />
            </label>
            <label>
              长度
              <input
                type="number"
                min="6"
                max="64"
                value={form.codeLength}
                onChange={(e) => set('codeLength', Number(e.target.value))}
              />
            </label>
          </div>
          <label>
            前缀
            <input value={form.codePrefix} onChange={(e) => set('codePrefix', e.target.value)} placeholder="SUMMER-" />
          </label>
          <label className="checkbox-label">
            <input
              type="checkbox"
              checked={form.checksumEnabled}
              onChange={(e) => set('checksumEnabled', e.target.checked)}
            />
            启用校验位
          </label>
        </>
      )}
    </>
  );
}
export function ValidityFields({ form, set }: Props) {
  return (
    <>
      <label>
        最大使用次数
        <input
          type="number"
          min="1"
          max="1000000"
          value={form.maxUses}
          onChange={(e) => set('maxUses', Number(e.target.value))}
        />
      </label>
      {form.scopeToEnvironment && (
        <label>
          每玩家每码领取上限
          <input
            type="number"
            min="1"
            max={form.maxUses}
            value={form.maxUsesPerPlayer}
            onChange={(event) => set('maxUsesPerPlayer', Number(event.target.value))}
          />
        </label>
      )}
      <div className="inline-fields">
        <label>
          生效时间
          <input type="datetime-local" value={form.startsAt} onChange={(e) => set('startsAt', e.target.value)} />
        </label>
        <label>
          过期时间
          <input type="datetime-local" value={form.expiresAt} onChange={(e) => set('expiresAt', e.target.value)} />
        </label>
      </div>
      <label>
        渠道限制
        <input
          value={form.channels}
          onChange={(e) => set('channels', e.target.value)}
          placeholder="官网,活动页（留空为不限）"
        />
      </label>
      <label>
        区服限制
        <input value={form.zoneIds} onChange={(e) => set('zoneIds', e.target.value)} placeholder="1,2（留空为不限）" />
      </label>
      <label>
        平台限制
        <input value={form.platforms} onChange={(e) => set('platforms', e.target.value)} placeholder="PC,Mobile" />
      </label>
    </>
  );
}
export function RewardFields({ form, set }: Props) {
  return (
    <>
      <div className="inline-fields">
        <label>
          奖励包
          <input
            value={form.rewardPackageKey}
            onChange={(e) => set('rewardPackageKey', e.target.value)}
            placeholder="summer-reward"
          />
        </label>
        <label>
          奖励版本
          <input value={form.rewardVersion} onChange={(e) => set('rewardVersion', e.target.value)} placeholder="v1" />
        </label>
      </div>
      <label>
        奖励说明
        <input required value={form.reward} onChange={(e) => set('reward', e.target.value)} placeholder="金币 1000" />
      </label>
      <label className="checkbox-label">
        <input
          type="checkbox"
          checked={form.approvalRequired || form.scopeToEnvironment}
          disabled={form.scopeToEnvironment}
          onChange={(e) => set('approvalRequired', e.target.checked)}
        />
        需要审批后生成
      </label>
    </>
  );
}
