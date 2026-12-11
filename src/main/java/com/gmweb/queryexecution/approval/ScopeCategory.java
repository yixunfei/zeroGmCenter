package com.gmweb.queryexecution.approval;

/**
 * 主体/数据范围分类（R5 §2.2 规则 5）。
 *
 * <p>仅 {@link #SELF_SINGLE_GAME}（本人+单游戏项目默认域）在规则配置充分启用时
 * 才可能免审；其余类别命中 REQUIRED。分类来源为服务端事实，分类依据由后续
 * 受理方负责提供；本模块不读取安全上下文。
 */
public enum ScopeCategory {
  /** 本人 + 单游戏项目默认域。 */
  SELF_SINGLE_GAME,
  /** 跨游戏项目聚合。 */
  CROSS_GAME,
  /** 跨环境/跨区服聚合。 */
  CROSS_ENVIRONMENT,
  /** 计划代发身份（trigger/dispatch 以计划 owner 发起）。 */
  SCHEDULED_ON_BEHALF
}
