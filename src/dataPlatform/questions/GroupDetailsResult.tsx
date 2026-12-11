import { X } from 'lucide-react';
import { useState, type ReactNode } from 'react';
import type { ReadResult } from '../types';
import { ResultTable, StatusMessage } from '../components/Primitives';
import { useQueryRun } from './useQueryRun';
import { formatGroupLabel } from './resultViews';

export type Drilldown = (group: Record<string, unknown>, signal: AbortSignal, token?: string) => Promise<ReadResult>;

export function GroupDetailsResult({
  render,
  drilldown,
}: {
  render: (details?: (group: Record<string, unknown>) => void) => ReactNode;
  drilldown?: Drilldown;
}) {
  const [group, setGroup] = useState<Record<string, unknown>>();
  const details = useQueryRun('group-details');
  const open =
    drilldown &&
    ((next: Record<string, unknown>) => {
      setGroup(next);
      void details.run(async (signal) => ({ result: await drilldown(next, signal) }));
    });
  return (
    <>
      {render(open)}
      {group && (
        <section className="dq-config-summary" aria-label="分组明细">
          <h3>分组明细</h3>
          <p>
            {Object.entries(group)
              .map(([name, value]) => `${name} = ${formatGroupLabel(value, 'STRING')}`)
              .join(' · ')}
          </p>
          <StatusMessage busy={details.busy} error={details.current?.error} />
          {details.current?.result && <ResultTable result={details.current.result} />}
          <button
            type="button"
            onClick={() => {
              details.close();
              setGroup(undefined);
            }}
          >
            <X size={15} />
            {details.busy ? '取消明细读取' : '关闭明细'}
          </button>
        </section>
      )}
    </>
  );
}
