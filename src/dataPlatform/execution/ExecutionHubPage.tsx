import { useState } from 'react';
import { hasPermission, useAuth } from '../../auth';
import { ExportsPage } from '../../components/enterprise/ExportsPage';
import { ScheduledJobsPage } from '../../components/ScheduledJobsPage';
import { ExecutionWorkspace } from './ExecutionWorkspace';
import '../data-platform.css';
import '../questions/questions.css';

export function ExecutionHubPage({ kind }: { kind: 'exports' | 'schedules' }) {
  const { user } = useAuth();
  const canUseDatasets = !!user && hasPermission(user, 'query:read') && hasPermission(user, 'export:download');
  const [presets, setPresets] = useState(false);
  return (
    <div className="data-platform">
      {canUseDatasets && (
        <nav className="dp-tabs" aria-label="任务来源">
          <button aria-current={!presets ? 'page' : undefined} onClick={() => setPresets(false)}>
            {kind === 'exports' ? '业务数据导出' : '业务数据定时计划'}
          </button>
          <button aria-current={presets ? 'page' : undefined} onClick={() => setPresets(true)}>
            {kind === 'exports' ? '平台预设导出' : '命令与预设任务'}
          </button>
        </nav>
      )}
      {canUseDatasets && !presets ? (
        <ExecutionWorkspace focus={kind} />
      ) : kind === 'exports' ? (
        <ExportsPage />
      ) : (
        <ScheduledJobsPage />
      )}
    </div>
  );
}
