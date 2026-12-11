package com.gmweb.queryexecution.approval;

/**
 * 服务端可信事实输入（R5 §2.1、§3.1）。不可变值对象，不是 HTTP DTO；
 * 只承载本片实际消费的最小事实，不复制查询/权限模型。
 *
 * <p>构造方（后续受理方）负责验证事实的服务端来源；本模块不查询 SecurityContext、
 * 数据库、文件、网络、时钟或全局可变配置，不声称已证明端到端授权。
 *
 * <p>全部服务端事实必须经本规范构造器显式提供（H20-POLICY-FACTS-DEFAULT-01 修复）：
 * 对象型事实缺失（null）与非法执行上限构造即拒绝；不提供可省略字段的组装 Builder，
 * 必需事实不得缺省为已验证许可/干净字段/免审范围/捏造限额。布尔事实
 * （export:request 许可、源分类）没有省略形态，调用方必须显式给出。
 *
 * @param format 导出格式及可执行性（F-7/F-9）
 * @param exportRequestPermitted 主体是否具备 export:request 许可
 * @param fieldProfile 字段 EXPORT 维度投影（拒绝/脱敏或敏感命中/干净）
 * @param sourceHttp 数据源是否 HTTP 类源
 * @param completeHttpPagination HTTP 源是否具备已登记完整分页协议（游标含显式结束标记）
 * @param scopeCategory 主体/数据范围分类（服务端事实）
 * @param rowsEstimate 行规模估计
 * @param bytesEstimate 字节规模估计
 * @param requestedMaxRows 原始请求行上限；0 表示不指定，负值输入错误
 * @param requestedMaxBytes 原始请求字节上限；0 表示不指定，负值输入错误
 * @param currentExecutionLimitsRows 当前执行上限（合法配置值，&ge;1）
 * @param currentExecutionLimitsBytes 当前执行上限（合法配置值，&ge;1024）
 * @param rules 创建时审批规则配置快照
 */
public record ApprovalFacts(
    ExportFormat format,
    boolean exportRequestPermitted,
    FieldExportProfile fieldProfile,
    boolean sourceHttp,
    boolean completeHttpPagination,
    ScopeCategory scopeCategory,
    SizeEstimate rowsEstimate,
    SizeEstimate bytesEstimate,
    long requestedMaxRows,
    long requestedMaxBytes,
    long currentExecutionLimitsRows,
    long currentExecutionLimitsBytes,
    ApprovalRuleConfig rules) {

  public ApprovalFacts {
    java.util.Objects.requireNonNull(format, "format");
    java.util.Objects.requireNonNull(fieldProfile, "fieldProfile");
    java.util.Objects.requireNonNull(scopeCategory, "scopeCategory");
    java.util.Objects.requireNonNull(rowsEstimate, "rowsEstimate");
    java.util.Objects.requireNonNull(bytesEstimate, "bytesEstimate");
    java.util.Objects.requireNonNull(rules, "rules");
    if (requestedMaxRows < 0) throw new IllegalArgumentException("requestedMaxRows 负值输入错误");
    if (requestedMaxBytes < 0) throw new IllegalArgumentException("requestedMaxBytes 负值输入错误");
    if (currentExecutionLimitsRows < 1)
      throw new IllegalArgumentException("当前执行行上限必须为合法配置值");
    if (currentExecutionLimitsBytes < 1024)
      throw new IllegalArgumentException("当前执行字节上限必须为合法配置值");
  }
}
