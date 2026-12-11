import { useEffect, useRef, useState } from 'react';
import { ianaTimeZones } from '../dataPlatform/components/timeZones';
import {
  clearServerMaintenance,
  previewServerMaintenance,
  saveServerMaintenance,
  type ServerMaintenanceDraft,
  type ServerMaintenanceEndpoint,
  type ServerMaintenancePreview,
} from '../enterpriseApi';
import { useNotice } from '../notifications';

export type ServerMaintenanceTarget = {
  id: number;
  name: string;
  version: number;
  maintenanceStartsAt?: string | null;
  maintenanceEndsAt?: string | null;
  maintenanceZoneId?: string | null;
};

function localValue(instant: string | null | undefined, timeZone: string, withOffset = false) {
  if (!instant) return '';
  try {
    const date = new Intl.DateTimeFormat('sv-SE', {
      timeZone,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hourCycle: 'h23',
      ...(withOffset ? { timeZoneName: 'longOffset' } : {}),
    });
    return date.format(new Date(instant)).replace(' ', 'T');
  } catch {
    return '';
  }
}

export function serverMaintenanceLabel(instant: string, timeZone: string) {
  return localValue(instant, timeZone, true).replace('T', ' ') || instant;
}

function WindowEndpoint({
  label,
  local,
  offset,
  busy,
  preview,
  onChangeTime,
  onChangeOffset,
}: {
  label: string;
  local: string;
  offset?: string;
  busy: boolean;
  preview?: ServerMaintenanceEndpoint;
  onChangeTime: (value: string) => void;
  onChangeOffset: (value: string) => void;
}) {
  return (
    <div className="config-form">
      <label>
        {label}
        <input
          type="datetime-local"
          step="1"
          value={local}
          disabled={busy}
          onChange={(e) => onChangeTime(e.target.value)}
        />
      </label>
      {!!preview?.offsetOptions.length && (preview.offsetOptions.length > 1 || preview.error) && (
        <label>
          {label} UTC 偏移
          <select value={offset ?? ''} disabled={busy} onChange={(e) => onChangeOffset(e.target.value)}>
            <option value="">请选择偏移</option>
            {preview.offsetOptions.map((choice) => (
              <option key={choice} value={choice}>
                {choice}
              </option>
            ))}
          </select>
        </label>
      )}
      {preview?.error && <span className="error">{preview.error}</span>}
      {preview?.instant && <span className="muted">{preview.instant.replace('T', ' ').replace('Z', ' UTC')}</span>}
    </div>
  );
}

export function ServerMaintenancePanel({
  server,
  stale,
  onClose,
  onComplete,
}: {
  server: ServerMaintenanceTarget;
  stale: boolean;
  onClose: () => void;
  onComplete: () => Promise<void>;
}) {
  const notice = useNotice();
  const timeZone = server.maintenanceZoneId ?? Intl.DateTimeFormat().resolvedOptions().timeZone ?? 'UTC';
  const [draft, setDraft] = useState<ServerMaintenanceDraft>(() => ({
    timeZone,
    startLocal: localValue(server.maintenanceStartsAt, timeZone),
    endLocal: localValue(server.maintenanceEndsAt, timeZone),
  }));
  const [result, setResult] = useState<ServerMaintenancePreview>();
  const [checked, setChecked] = useState(false);
  const [busy, setBusy] = useState(false);
  const current = useRef<AbortController | null>(null);
  useEffect(() => () => current.current?.abort(), []);

  function edit(change: Partial<ServerMaintenanceDraft>, keepOffsetChoices = false) {
    setDraft((value) => ({ ...value, ...change }));
    setResult((plan) =>
      plan && keepOffsetChoices
        ? {
            start: { ...plan.start, instant: null, error: null },
            end: { ...plan.end, instant: null, error: null },
            valid: false,
            error: null,
          }
        : undefined,
    );
    setChecked(false);
  }

  async function submit(action: 'preview' | 'save' | 'clear') {
    if (action === 'clear' && !window.confirm(`清除 ${server.name} 的维护窗口？`)) return;
    const request = new AbortController();
    current.current = request;
    setBusy(true);
    try {
      if (action === 'preview') {
        setChecked(false);
        const preview = await previewServerMaintenance(server.id, draft, request.signal);
        if (!request.signal.aborted) {
          setResult(preview);
          setChecked(preview.valid);
        }
        return;
      }
      if (action === 'save') await saveServerMaintenance(server.id, server.version, draft, request.signal);
      else await clearServerMaintenance(server.id, server.version, request.signal);
      if (request.signal.aborted) return;
      notice.success(action === 'save' ? '维护窗口已保存' : '维护窗口已清除');
      onClose();
      await onComplete();
    } catch (error) {
      if (!request.signal.aborted) notice.error(error, '维护窗口操作失败');
    } finally {
      if (!request.signal.aborted) setBusy(false);
    }
  }

  const zones = ianaTimeZones.includes(draft.timeZone) ? ianaTimeZones : [draft.timeZone, ...ianaTimeZones];
  return (
    <section className="panel config-form" aria-label="区服维护窗口">
      <h3>{server.name} 的维护窗口</h3>
      <p>登记本次维护时段。开关服和登录变更仍由现有操作流程执行。</p>
      <label>
        维护时区
        <select
          value={draft.timeZone}
          disabled={busy}
          onChange={(e) => edit({ timeZone: e.target.value, startOffset: undefined, endOffset: undefined })}
        >
          {zones.map((zone) => (
            <option key={zone}>{zone}</option>
          ))}
        </select>
      </label>
      <div className="inline-fields">
        <WindowEndpoint
          label="维护开始"
          local={draft.startLocal}
          offset={draft.startOffset}
          busy={busy}
          preview={result?.start}
          onChangeTime={(startLocal) => edit({ startLocal, startOffset: undefined })}
          onChangeOffset={(startOffset) => edit({ startOffset: startOffset || undefined }, true)}
        />
        <WindowEndpoint
          label="维护结束"
          local={draft.endLocal}
          offset={draft.endOffset}
          busy={busy}
          preview={result?.end}
          onChangeTime={(endLocal) => edit({ endLocal, endOffset: undefined })}
          onChangeOffset={(endOffset) => edit({ endOffset: endOffset || undefined }, true)}
        />
      </div>
      {result?.error && <p className="error">{result.error}</p>}
      {stale && <p className="error">区服配置已有更新，请关闭后重新打开维护窗口。</p>}
      <div className="toolbar">
        <button
          type="button"
          className="outline"
          disabled={busy || stale || !draft.startLocal || !draft.endLocal}
          onClick={() => void submit('preview')}
        >
          预览维护窗口
        </button>
        <button
          type="button"
          className="primary"
          disabled={busy || stale || !checked}
          onClick={() => void submit('save')}
        >
          保存维护窗口
        </button>
        {server.maintenanceStartsAt && (
          <button type="button" className="outline" disabled={busy || stale} onClick={() => void submit('clear')}>
            清除维护窗口
          </button>
        )}
        <button type="button" className="outline" disabled={busy} onClick={onClose}>
          关闭
        </button>
      </div>
    </section>
  );
}
