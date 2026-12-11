package com.gmweb.queryexecution.approval.decision;

import com.gmweb.queryexecution.ExportApprovalDecisionCommand;
import com.gmweb.queryexecution.ExportApprovalDecisionCommand.Verdict;
import com.gmweb.queryexecution.ExportApprovalDecisionResult;
import com.gmweb.queryexecution.ExportApprovalDecisionService;
import com.gmweb.queryexecution.approval.query.ApprovalDecisionView;
import com.gmweb.web.ApiResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审批裁决 HTTP 入口（H20-EXPORT-APPROVAL-HTTP-DECISION-API / R1，R3 §9 第 5 步）。
 *
 * <p>独立于只读控制器，避免改变既有 GET 详情/pending 的异常语义。控制器只做严格请求解析、
 * P-3 请求门禁并委托 {@link ExportApprovalDecisionService#decide}；不预读任务行、不拼 CAS、
 * 不重排内核分类、不在事务后重读。方向由路径固定，请求体没有 verdict。
 */
@RestController
@RequestMapping("/api/data-platform")
public class DatasetApprovalDecisionController {

  private final ExportApprovalDecisionService decisions;
  private final ApprovalDecisionAvailability availability;

  public DatasetApprovalDecisionController(
      ExportApprovalDecisionService decisions, ApprovalDecisionAvailability availability) {
    this.decisions = decisions;
    this.availability = availability;
  }

  @PostMapping("/jobs/{id}/approve")
  @PreAuthorize("@authorizationService.has(authentication, 'export:approve')")
  public ResponseEntity<ApiResponse<ApprovalDecisionView>> approve(
      @PathVariable long id, @RequestBody(required = false) ApprovalDecisionRequest request) {
    return decide(id, Verdict.APPROVE, request);
  }

  @PostMapping("/jobs/{id}/reject")
  @PreAuthorize("@authorizationService.has(authentication, 'export:approve')")
  public ResponseEntity<ApiResponse<ApprovalDecisionView>> reject(
      @PathVariable long id, @RequestBody(required = false) ApprovalDecisionRequest request) {
    return decide(id, Verdict.REJECT, request);
  }

  private ResponseEntity<ApiResponse<ApprovalDecisionView>> decide(
      long id, Verdict verdict, ApprovalDecisionRequest request) {
    String fingerprint =
        ApprovalFingerprintValidator.requireValid(
            request == null ? null : request.approvalFingerprint());
    availability.requireAvailable();
    ExportApprovalDecisionResult result =
        decisions.decide(new ExportApprovalDecisionCommand(id, verdict, fingerprint));
    return ApprovalDecisionHttpMapper.response(id, result);
  }
}
