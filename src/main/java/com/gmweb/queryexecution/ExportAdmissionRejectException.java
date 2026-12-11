package com.gmweb.queryexecution;

/**
 * 受理领域拒绝（H20-ADMISSION-WIRING-DISPATCH-ATOMICITY-01）：发生在任何建行/审计写入
 * 之前的业务拒绝（REJECT 判定、装配事实缺失、同键异查询），语义与
 * {@link IllegalArgumentException} 一致（HTTP 400），由受理门面在"建行前领域分类阶段"
 * 统一包装抛出。写入/审计阶段的异常不属于领域拒绝，不包装、原样传播。
 *
 * <p>计划 dispatch 只以本类型（连同 {@link ExportAdmissionConflictException} 与
 * AccessDeniedException）识别领域拒绝并暂停/BLOCKED；其他异常（含审计失败、数据库
 * 完整性异常）传播令计划/租户/任务/审计外层事务整体回滚。
 */
public class ExportAdmissionRejectException extends IllegalArgumentException {

  public ExportAdmissionRejectException(String message, Throwable cause) {
    super(message, cause);
  }
}
