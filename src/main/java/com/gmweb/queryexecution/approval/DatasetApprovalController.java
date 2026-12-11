package com.gmweb.queryexecution.approval;

import com.gmweb.queryexecution.approval.query.ExportApprovalQueryService;
import com.gmweb.queryexecution.approval.query.JobDetailView;
import com.gmweb.queryexecution.approval.query.PendingApprovalPage;
import com.gmweb.web.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审批只读 HTTP 入口（H20-EXPORT-APPROVAL-HTTP-READ-API / R1，R3 §9 第 4 步）。
 *
 * <p>独立于 {@code DatasetExecutionController}，不继承其类级 {@code query:read}：owner 详情由
 * 查询服务要求 {@code query:read}，非 owner 审批详情只要求 {@code export:approve}。控制器不预读
 * 任务行、不重排授权分支、不把 {@code X-Game} 当授权，也不接触决策/下载/取消/审计。
 */
@RestController
@RequestMapping("/api/data-platform")
public class DatasetApprovalController {

  private final ExportApprovalQueryService query;

  public DatasetApprovalController(ExportApprovalQueryService query) {
    this.query = query;
  }

  /** 单任务详情；租户隔离、owner/approver 分支与值披露全部由查询服务决定。 */
  @GetMapping("/jobs/{id}")
  @PreAuthorize("isAuthenticated()")
  public ApiResponse<JobDetailView> detail(@PathVariable long id) {
    return ApiResponse.ok(query.detail(id));
  }

  /** 同租户待决列表；参数默认/边界与有界 keyset 分页由查询服务决定。 */
  @GetMapping("/approvals/pending")
  @PreAuthorize("@authorizationService.has(authentication, 'export:approve')")
  public ApiResponse<PendingApprovalPage> pending(
      @RequestParam(required = false) Long afterId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) Long gameId) {
    return ApiResponse.ok(query.pending(afterId, limit, gameId));
  }
}
