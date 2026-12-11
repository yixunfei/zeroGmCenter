package com.gmweb.queryexecution;

/**
 * P-3 批准 TTL 未显式配置正值时裁决内核不可用（失败关闭）。
 *
 * <p>R5 §5.2/§13：APPROVED 有效期只能由 G-1 写入 DB now+TTL，禁止产生 NULL 批准有效期，
 * 禁止把 24h 当默认值。该异常在触行前抛出，不接触任何任务行。
 */
public class ExportApprovalDecisionUnavailableException extends IllegalStateException {
  public ExportApprovalDecisionUnavailableException(String message) {
    super(message);
  }
}
