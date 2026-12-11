import { useEffect, useRef, useState } from 'react';
import { applyServerImport, previewServerImport, type ServerImportPreview } from '../enterpriseApi';
import { useNotice } from '../notifications';
import type { PlatformEnvironment } from '../platformApi';

const template = 'name\tregion\tcapacity\ttags\tsortOrder';
const maxLength = 40_000;

export function ServerImportPanel({
  environment,
  onClose,
  onComplete,
}: {
  environment: PlatformEnvironment;
  onClose: () => void;
  onComplete: () => Promise<void>;
}) {
  const notice = useNotice();
  const [text, setText] = useState(template);
  const [plan, setPlan] = useState<ServerImportPreview>();
  const [busy, setBusy] = useState(false);
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);

  function edit(value: string) {
    setText(value);
    setPlan(undefined);
  }

  async function readFile(file: File) {
    if (file.size > maxLength * 4) {
      notice.error(new Error('文件超出区服清单长度限制'));
      return;
    }
    setBusy(true);
    try {
      const content = await file.text();
      if (content.length > maxLength) throw new Error('区服清单最多 40000 字符');
      edit(content);
    } catch (error) {
      notice.error(error, '读取区服清单失败');
    } finally {
      setBusy(false);
    }
  }

  async function submit(confirm: boolean) {
    const controller = new AbortController();
    request.current = controller;
    setBusy(true);
    const draft = { environmentId: environment.id, text };
    try {
      if (confirm && plan?.stamp) {
        const { createdIds } = await applyServerImport(draft, plan.stamp, controller.signal);
        if (controller.signal.aborted) return;
        notice.success(`已导入 ${createdIds.length} 个区服`);
        onClose();
        await onComplete();
      } else {
        setPlan(undefined);
        const preview = await previewServerImport(draft, controller.signal);
        if (!controller.signal.aborted) setPlan(preview);
      }
    } catch (error) {
      if (!controller.signal.aborted) {
        setPlan(undefined);
        notice.error(error, confirm ? '导入失败，请重新预览' : '区服预览失败');
      }
    } finally {
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  return (
    <section className="panel config-form" aria-label="批量导入区服">
      <h3>导入至 {environment.name}</h3>
      <p>粘贴含表头的表格，或选择 UTF-8 TSV 文件。每批最多 50 行，容量与排序留空时为 0。</p>
      <label>
        TSV 文件
        <input
          type="file"
          accept=".tsv,.txt,text/tab-separated-values"
          disabled={busy}
          onChange={(event) => {
            const file = event.target.files?.[0];
            if (file) void readFile(file);
            event.target.value = '';
          }}
        />
      </label>
      <label>
        区服清单
        <textarea
          rows={6}
          value={text}
          maxLength={maxLength}
          disabled={busy}
          spellCheck={false}
          onChange={(event) => edit(event.target.value)}
        />
      </label>
      {plan && (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                {['行号', '区服', '区域', '容量', '标签', '排序', '校验结果'].map((label) => (
                  <th key={label}>{label}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {plan.rows.map((row) => (
                <tr key={row.line}>
                  <td>{row.line}</td>
                  <td>{row.name}</td>
                  <td>{row.region}</td>
                  <td>{row.capacity}</td>
                  <td>{row.tags}</td>
                  <td>{row.sortOrder}</td>
                  <td>{row.error ?? '可创建'}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <div className="toolbar">
        <button type="button" className="outline" disabled={busy || !text.trim()} onClick={() => void submit(false)}>
          预览导入
        </button>
        {plan?.valid && plan.stamp && (
          <button type="button" className="primary" disabled={busy} onClick={() => void submit(true)}>
            确认创建 {plan.rows.length} 个区服
          </button>
        )}
        <button type="button" className="outline" disabled={busy} onClick={onClose}>
          取消导入
        </button>
      </div>
    </section>
  );
}
