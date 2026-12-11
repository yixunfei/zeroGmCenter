import { useResourceList } from './enterprise/useResourceList';
import { BatchForm } from './redeem/BatchForm';
import { BatchList } from './redeem/BatchList';
import { BatchStatistics, useBatchStatistics } from './redeem/BatchStatistics';
import type { RedeemBatch } from './redeem/types';
import { useScope } from '../scope';

export function ScopedRedeemCodeManagementPage() {
  const { gameId, environmentId, environments } = useScope();
  const selection = environments.find(
    (environment) => environment.id === environmentId && environment.gameId === gameId,
  );
  return <RedeemCodeManagementPage key={JSON.stringify([gameId, environmentId])} environmentName={selection?.name} />;
}

export function RedeemCodeManagementPage({ environmentName }: { environmentName?: string } = {}) {
  const { items, reload } = useResourceList<RedeemBatch>('/api/redeem-codes/batches');
  const statistics = useBatchStatistics();
  return (
    <>
      <div className="page-title">
        <div>
          <h1>兑换码中心</h1>
          <p>支持固定码、批量随机码、前缀、校验位、有效期、使用次数及渠道/区服/平台限制。</p>
        </div>
        <button className="outline" onClick={reload}>
          刷新
        </button>
      </div>
      <div className="grid two redeem-management-grid">
        <BatchForm reload={reload} environmentName={environmentName} />
        <BatchList batches={items} reload={reload} inspect={statistics.inspect} />
      </div>
      <BatchStatistics {...statistics} />
    </>
  );
}
