import { useEffect, useRef, useState } from 'react';
import {
  checkProposedServerBindings,
  serverBindingLabels,
  type ServerBindingCheck,
  type ServerBindingPlan,
  type ServerBindings,
} from '../enterpriseApi';

export function ServerBindingPreview({
  plan,
  serverId,
  canCheck,
  busy,
  name,
  onApply,
  onClose,
}: {
  plan: ServerBindingPlan;
  serverId: number;
  canCheck: boolean;
  busy: boolean;
  name: (key: keyof ServerBindings, id: number | null) => string;
  onApply: () => void;
  onClose: () => void;
}) {
  const [checking, setChecking] = useState(false);
  const [checks, setChecks] = useState<ServerBindingCheck[]>([]);
  const [error, setError] = useState('');
  const probe = useRef<AbortController | undefined>(undefined);
  useEffect(() => () => probe.current?.abort(), []);
  const fields = (Object.keys(serverBindingLabels) as (keyof ServerBindings)[]).filter(
    (key) => plan.current[key] !== plan.proposed[key],
  );
  const showCheck = canCheck && fields.some((key) => plan.proposed[key] != null);

  async function check() {
    if (probe.current || !showCheck) return;
    const controller = new AbortController();
    probe.current = controller;
    setChecking(true);
    setChecks([]);
    setError('');
    try {
      const report = await checkProposedServerBindings(serverId, plan, controller.signal);
      if (!controller.signal.aborted) setChecks(report.checks);
    } catch (failure) {
      if (!controller.signal.aborted) setError((failure as Error).message || '连通性测试失败');
    } finally {
      if (!controller.signal.aborted) {
        probe.current = undefined;
        setChecking(false);
      }
    }
  }

  return (
    <section className="panel" aria-label="区服改绑影响">
      <h3>改绑影响</h3>
      <div className="table-scroll">
        <table>
          <thead>
            <tr>
              <th>绑定</th>
              <th>当前</th>
              <th>拟变更</th>
            </tr>
          </thead>
          <tbody>
            {fields.map((key) => (
              <tr key={key}>
                <th scope="row">{serverBindingLabels[key]}</th>
                <td>{name(key, plan.current[key])}</td>
                <td>{name(key, plan.proposed[key])}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {plan.resetsObservation && <p>更新探测 API 后需重新读取区服状态。</p>}
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      {checks.length > 0 && (
        <ul aria-label="拟绑定连通性">
          {checks.map(({ binding, reachable }) => (
            <li key={binding}>
              {serverBindingLabels[binding]} · {reachable ? '测试通过' : '测试失败'}
            </li>
          ))}
        </ul>
      )}
      <div className="toolbar">
        {showCheck && (
          <button type="button" className="outline" disabled={busy || checking} onClick={() => void check()}>
            {checking ? '正在测试连通性…' : '测试拟绑定连通性'}
          </button>
        )}
        <button type="button" className="primary" disabled={busy || checking} onClick={onApply}>
          确认改绑
        </button>
        <button type="button" className="outline" disabled={busy} onClick={onClose}>
          返回编辑
        </button>
      </div>
    </section>
  );
}
