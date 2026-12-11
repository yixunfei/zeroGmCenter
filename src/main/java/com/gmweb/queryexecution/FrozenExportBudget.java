package com.gmweb.queryexecution;

/**
 * 执行侧冻结预算视图（H20-EXPORT-APPROVAL-EXECUTION-BUDGET / R1，R5 §4.1/§4.3）。
 *
 * <p>唯一值源是任务行 allowed_max_rows/allowed_max_bytes；当前 {@link ExecutionLimits} 只在受理
 * 归一化（{@code ApprovalBudgetNormalizer}）与首次领取 strict 门（{@code ExportClaimApprovalGate}）
 * 使用，执行期五类消费点不再读取配置，因此配置变化既不扩大也不缩小在途/恢复任务的预算。
 *
 * <p>缺失或非正的冻结事实不属于可执行任务（迁移历史行按设计只保留终态）：这里失败关闭，
 * 不回落全局配置，也不重算预算或改写任务行。恢复重领沿用同一冻结列，本视图无缓存、无状态。
 */
record FrozenExportBudget(long rows, long bytes) {

  static FrozenExportBudget of(DatasetJob job) {
    Long rows = job.getAllowedMaxRows();
    Long bytes = job.getAllowedMaxBytes();
    if (rows == null || bytes == null || rows < 1 || bytes < 1)
      throw new IllegalArgumentException("任务缺少冻结导出预算，不能执行，请重新创建导出");
    return new FrozenExportBudget(rows, bytes);
  }
}
