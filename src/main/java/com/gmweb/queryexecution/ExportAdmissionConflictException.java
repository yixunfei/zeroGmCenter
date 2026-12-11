package com.gmweb.queryexecution;

/**
 * 受理领域冲突（H20-ADMISSION-WIRING-DISPATCH-ATOMICITY-01）：发生在任何建行/审计写入
 * 之前的受控冲突（同键异指纹、无受理指纹的锚行、企业队列额度上限），语义与
 * {@link IllegalStateException} 一致（HTTP 409），由受理门面在"建行前领域分类阶段"
 * 统一包装抛出。写入/审计阶段的异常不属于领域冲突，不包装、原样传播。
 *
 * <p>计划 dispatch 只以本类型（连同 {@link ExportAdmissionRejectException} 与
 * AccessDeniedException）识别领域拒绝并暂停/BLOCKED；其他异常（含审计失败、数据库
 * 完整性异常）传播令计划/租户/任务/审计外层事务整体回滚。
 */
public class ExportAdmissionConflictException extends IllegalStateException {

  public ExportAdmissionConflictException(String message, Throwable cause) {
    super(message, cause);
  }
}
