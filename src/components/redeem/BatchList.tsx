import type { RedeemBatch } from './types';
import { BatchActions } from './BatchActions';
type RowProps = { batch: RedeemBatch; inspect: (batch: RedeemBatch) => void; reload: () => Promise<void> };
export function BatchList({ batches, inspect, reload }: Omit<RowProps, 'batch'> & { batches: RedeemBatch[] }) {
  return (
    <section className="panel table-panel">
      <div className="panel-head">
        <div>
          <h3>批次列表</h3>
          <span>{batches.length} 个批次 · 所有生命周期操作均记录审计</span>
        </div>
      </div>
      {!batches.length ? (
        <div className="empty-state">
          <p>暂无兑换码批次</p>
          <span className="muted">从固定码或批量随机码开始创建。</span>
        </div>
      ) : (
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>批次</th>
                <th>类型</th>
                <th>数量/使用</th>
                <th>有效期</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {batches.map((batch) => (
                <BatchRow key={batch.id} batch={batch} inspect={inspect} reload={reload} />
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
function BatchRow({ batch, inspect, reload }: RowProps) {
  return (
    <tr>
      <td>
        <b>{batch.name}</b>
        <br />
        <small>{batch.rewardPackageKey || batch.rewardJson || '奖励已配置'}</small>
        {batch.gameEnvironmentId != null && <small> · 环境 #{batch.gameEnvironmentId}</small>}
      </td>
      <td>{batch.codeType}</td>
      <td>
        {batch.quantity}
        <br />
        {batch.gameEnvironmentId == null && <small>已使用 {batch.usedCount || 0}</small>}
      </td>
      <td>
        {batch.startsAt || '立即'}
        <br />
        {batch.expiresAt || '永不过期'}
      </td>
      <td>
        <span className={'badge ' + (batch.status === 'INVALIDATED' ? 'danger' : 'success')}>{batch.status}</span>
      </td>
      <td>
        <BatchActions batch={batch} inspect={inspect} reload={reload} />
      </td>
    </tr>
  );
}
