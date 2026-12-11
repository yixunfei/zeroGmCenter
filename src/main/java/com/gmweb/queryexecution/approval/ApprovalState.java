package com.gmweb.queryexecution.approval;

/**
 * 审批轴状态（R5 §5.1、§10.2）。只表达持久化状态，不提供批准/拒绝业务方法；
 * 裁决由后续切片（G-1/G-1R CAS）负责。
 *
 * <p>历史迁移行的终态标记 {@link #NOT_REQUIRED} 仅表示"历史、不重领"，
 * 不得被执行侧当作新行授权；{@code null} 审批轴同样不表示免审。
 */
public enum ApprovalState {
  NOT_REQUIRED,
  PENDING,
  APPROVED,
  REJECTED
}
