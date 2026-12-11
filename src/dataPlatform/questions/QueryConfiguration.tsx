import { useCallback } from 'react';
import { scopeOptions } from '../api';
import { useRemote } from '../useRemote';
import { operators } from '../components/FilterEditor';
import { ConditionGroupSummary } from '../components/ConditionGroupSummary';
import { relativeTimeLabel } from '../components/relativeTime';
import { DIMENSION_LABELS, type Context, type Dimension, type Filter } from '../types';
import type { Question } from './types';
import { AGGREGATE_OPERATION_LABELS } from './resultViews';
import { aggregationGroupsLabel } from './timeBuckets';

export function QueryConfiguration({ question }: { question: Question }) {
  const query = question.definition;
  return (
    <div className="dq-config-summary">
      <h3>已保存的查询配置</h3>
      <ScopeDescription gameId={question.gameId} context={query.context} />
      {!query.aggregation && <p>结果字段：{query.fields.join('、')}</p>}
      {query.aggregation && (
        <>
          <p>分组：{aggregationGroupsLabel(query.aggregation)}</p>
          <p>
            指标：
            {query.aggregation.metrics
              .map(
                (metric, index) =>
                  question.presentation?.metricLabels[`__gm_metric_${index}`] ||
                  [AGGREGATE_OPERATION_LABELS[metric.operation], metric.field].filter(Boolean).join(' '),
              )
              .join('、')}
          </p>
        </>
      )}
      {!!question.presentation?.runParameters.length && (
        <p>运行参数 {question.presentation.runParameters.join('、')}</p>
      )}
      <p>筛选条件：{!query.filters.length && !query.filterGroup && '无用户筛选，管理员强制范围仍然生效。'}</p>
      {!!query.filters.length && (
        <ul>
          {query.filters.map((filter, index) => (
            <li key={index}>{filterLabel(filter)}</li>
          ))}
        </ul>
      )}
      {query.filterGroup && <ConditionGroupSummary group={query.filterGroup} renderFilter={filterLabel} />}
      <p>
        排序：
        {query.aggregation
          ? query.aggregation.groups.length
            ? '按分组字段依次升序'
            : '整体统计，无需排序'
          : query.sort.map((sort) => `${sort.field} ${sort.descending ? '降序' : '升序'}`).join(' → ') ||
            '由数据源决定'}
      </p>
      <p>
        每页 {query.limit} 行；共享范围：
        {question.visibility === 'PRIVATE'
          ? '仅自己和平台管理员'
          : question.visibility === 'TEAM'
            ? '指定团队'
            : '当前项目的数据授权成员'}
        。
      </p>
    </div>
  );
}

function filterLabel(filter: Filter) {
  const comparison = operators.find(([key]) => key === filter.operator)?.[1] ?? filter.operator;
  const condition = `${filter.field} ${comparison}`;
  if (filter.operator === 'IS_NULL' || filter.operator === 'NOT_NULL') return condition;
  if (filter.operator === 'IN_RELATIVE_TIME')
    return filter.relativeTime ? `${filter.field} ${relativeTimeLabel(filter.relativeTime)}` : condition;
  return `${condition} ${Array.isArray(filter.value) ? filter.value.join('、') : String(filter.value)}`;
}
export function ScopeDescription({ gameId, context }: { gameId: number; context: Context }) {
  const options = useRemote(useCallback(() => scopeOptions(gameId), [gameId]));
  const values: Record<Dimension, string | number | null> = {
    ENVIRONMENT: context.environmentId,
    REGION: context.regionKey,
    CHANNEL: context.channelKey,
    ZONE: context.zoneId,
  };
  return (
    <p className="dp-help">
      业务范围：
      {(Object.keys(values) as Dimension[])
        .map((dimension) => {
          const value = values[dimension];
          const label =
            value == null
              ? '未指定'
              : options.value?.[dimension].find((item) => item.value === String(value))?.label || `标识 ${value}`;
          return `${DIMENSION_LABELS[dimension]} ${label}`;
        })
        .join(' · ')}
      。未指定的维度按已配置路由处理。
    </p>
  );
}
