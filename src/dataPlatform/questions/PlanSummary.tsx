import { GitBranch, ShieldCheck, Timer } from 'lucide-react';
import { CONNECTORS } from '../types';
import type { PreviewPlan } from './types';

export function PlanSummary({ plan, requiresReview = false }: { plan: PreviewPlan; requiresReview?: boolean }) {
  return (
    <section className="dq-plan" aria-label="查询执行范围">
      <h3>
        <GitBranch size={17} /> 执行范围
      </h3>
      {requiresReview && (
        <p className="dq-review" role="alert">
          来源配置已变化。请确认当前范围，编辑并重新校验保存后运行。
        </p>
      )}
      <dl>
        <div>
          <dt>业务数据</dt>
          <dd>{plan.datasetName}</dd>
        </div>
        <div>
          <dt>数据来源</dt>
          <dd>{CONNECTORS[plan.sourceType as keyof typeof CONNECTORS]?.label || plan.sourceType}</dd>
        </div>
        <div>
          <dt>匹配路由</dt>
          <dd>{plan.routeName}</dd>
        </div>
        <div>
          <dt>
            <ShieldCheck size={14} /> 强制范围条件
          </dt>
          <dd>{plan.enforcedConditionCount} 项</dd>
        </div>
        <div>
          <dt>结果预算</dt>
          <dd>
            {plan.limit} 行 / {plan.maxBytes / 1_000_000} MB
          </dd>
        </div>
        <div>
          <dt>
            <Timer size={14} /> 单次请求超时
          </dt>
          <dd>{plan.timeoutSeconds} 秒</dd>
        </div>
      </dl>
      <ul>
        {plan.notices.map((notice) => (
          <li key={notice}>{notice}</li>
        ))}
      </ul>
    </section>
  );
}
