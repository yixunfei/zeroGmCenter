import { useCallback, useEffect, useState } from 'react';
import { QueryPage as Layout, DataTable } from '../index';
import { Permission } from '../Permission';
import { useAuth } from '../../auth';
import { useNotice } from '../../notifications';
import { downloadText } from '../../download';
import {
  approveExport,
  rejectExport,
  downloadExport,
  listExportJobs,
  requestExport,
  type ExportJob,
} from '../../enterpriseApi';

export function ExportsPage() {
  const [jobs, setJobs] = useState<ExportJob[]>([]);
  const [queryKey, setQueryKey] = useState('');
  const [format, setFormat] = useState('CSV');
  const [busy, setBusy] = useState(false);
  const notice = useNotice();
  const showError = notice.error;
  const reload = useCallback(async () => {
    try {
      setJobs(await listExportJobs());
    } catch (error) {
      showError(error, '导出列表加载失败');
    }
  }, [showError]);
  useEffect(() => {
    void reload();
  }, [reload]);
  const act = async (action: () => Promise<unknown>, message: string) => {
    setBusy(true);
    try {
      await action();
      notice.success(message);
      await reload();
    } catch (error) {
      notice.error(error, '导出操作失败');
    } finally {
      setBusy(false);
    }
  };
  return (
    <Layout title="导出中心" description="导出当前查询页，支持审批、CSV/JSON 下载及审计">
      <div className="toolbar">
        <Permission permission="export:request">
          <input
            aria-label="查询标识"
            value={queryKey}
            onChange={(event) => setQueryKey(event.target.value)}
            placeholder="queryKey"
          />
          <select aria-label="导出格式" value={format} onChange={(event) => setFormat(event.target.value)}>
            <option>CSV</option>
            <option>JSON</option>
          </select>
          <button
            disabled={busy || !queryKey.trim()}
            onClick={() => act(() => requestExport(queryKey.trim(), { page: 0, pageSize: 1000 }, format), '导出已提交')}
          >
            申请导出
          </button>
        </Permission>
        <button className="outline" disabled={busy} onClick={reload}>
          刷新
        </button>
      </div>
      <DataTable>
        <table>
          <thead>
            <tr>
              <th>ID</th>
              <th>查询</th>
              <th>状态</th>
              <th>行数</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {jobs.map((job) => (
              <ExportRow key={job.id} job={job} busy={busy} act={act} />
            ))}
          </tbody>
        </table>
        {!jobs.length && <p className="muted">暂无导出任务</p>}
      </DataTable>
    </Layout>
  );
}

function ExportRow({
  job,
  busy,
  act,
}: {
  job: ExportJob;
  busy: boolean;
  act: (action: () => Promise<unknown>, message: string) => Promise<void>;
}) {
  const { user } = useAuth();
  const download = async () => {
    const content = await downloadExport(job.id);
    const json = job.format === 'JSON';
    downloadText(
      content,
      `export-${job.id}.${json ? 'json' : 'csv'}`,
      json ? 'application/json' : 'text/csv;charset=utf-8',
    );
  };
  return (
    <tr>
      <td>{job.id}</td>
      <td>{job.queryKey}</td>
      <td>
        {job.status}
        {job.failureReason && <p>{job.failureReason}</p>}
      </td>
      <td>{job.rowCount}</td>
      <td>
        {job.status === 'SUCCEEDED' && (
          <Permission permission="export:download">
            <button disabled={busy} onClick={() => act(download, '文件已下载')}>
              下载 {job.format}
            </button>
          </Permission>
        )}
        {job.status === 'PENDING_APPROVAL' && (
          <Permission permission="export:approve">
            <button
              disabled={busy || job.requestedBy === user?.username}
              onClick={() => act(() => approveExport(job.id), '导出已批准')}
            >
              批准
            </button>
            <button
              disabled={busy || job.requestedBy === user?.username}
              onClick={() => act(() => rejectExport(job.id), '导出已拒绝')}
            >
              拒绝
            </button>
          </Permission>
        )}
      </td>
    </tr>
  );
}
