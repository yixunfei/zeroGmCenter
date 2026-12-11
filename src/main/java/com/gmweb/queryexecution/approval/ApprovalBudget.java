package com.gmweb.queryexecution.approval;

/**
 * 冻结预算（R5 §3.1 F-8、§4.1–4.2）。创建时归一化生成一次，
 * 之后批准、首次领取、在途、恢复均不改本值。
 *
 * @param rows 归一化允许行上限，&ge;1
 * @param bytes 归一化允许字节上限，&ge;1024
 */
public record ApprovalBudget(long rows, long bytes) {

  public ApprovalBudget {
    if (rows < 1) throw new IllegalArgumentException("冻结行预算必须 >= 1");
    if (bytes < 1024) throw new IllegalArgumentException("冻结字节预算必须 >= 1024");
  }
}
