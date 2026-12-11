package com.gmweb.queryexecution.approval.decision;

import com.gmweb.queryexecution.ExportApprovalDecisionResult;
import com.gmweb.queryexecution.approval.query.ApprovalDecisionView;
import com.gmweb.web.ApiResponse;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * 裁决内核结果 → HTTP 映射（R3 §2.3/§2.5/§6.2）。
 *
 * <p>只有 APPROVED/REJECTED/ALREADY_DECIDED 返回 200 + data；失败一律
 * {@link ApiResponse#failure} 且不含 data、行内指纹、owner 或过滤值。200 映射前校验
 * 行内指纹为 64 位小写 hex，不满足则 500 APPROVAL_INVARIANT，绝不反射请求指纹伪造成功。
 */
final class ApprovalDecisionHttpMapper {

  private static final Pattern LOWER_HEX64 = Pattern.compile("^[0-9a-f]{64}$");

  private ApprovalDecisionHttpMapper() {}

  static ResponseEntity<ApiResponse<ApprovalDecisionView>> response(
      long jobId, ExportApprovalDecisionResult result) {
    return switch (result.outcome()) {
      case APPROVED, REJECTED, ALREADY_DECIDED -> success(jobId, result);
      case SELF_APPROVAL_FORBIDDEN ->
          failure(
              HttpStatus.FORBIDDEN,
              "APPROVAL_SELF_FORBIDDEN",
              "不能审批自己发起的任务",
              result);
      case NOT_FOUND ->
          failure(HttpStatus.NOT_FOUND, "APPROVAL_NOT_FOUND", "审批任务不存在", result);
      case FINGERPRINT_MISMATCH ->
          failure(
              HttpStatus.CONFLICT,
              "APPROVAL_FINGERPRINT_MISMATCH",
              "审批指纹与任务不一致",
              result);
      case OPPOSITE_DECISION ->
          failure(
              HttpStatus.CONFLICT, "APPROVAL_OPPOSITE_DECISION", "任务已作出相反裁决", result);
      case NOT_QUEUED ->
          failure(HttpStatus.CONFLICT, "APPROVAL_NOT_QUEUED", "任务当前不可裁决", result);
      case PENDING_EXPIRED ->
          failure(HttpStatus.CONFLICT, "APPROVAL_PENDING_EXPIRED", "审批已过期", result);
    };
  }

  private static ResponseEntity<ApiResponse<ApprovalDecisionView>> success(
      long jobId, ExportApprovalDecisionResult result) {
    if (result.approvalFingerprint() == null
        || !LOWER_HEX64.matcher(result.approvalFingerprint()).matches()
        || result.facts() == null)
      throw new ApprovalDecisionInvariantException();
    return ResponseEntity.ok(ApiResponse.ok(ApprovalDecisionView.of(jobId, result)));
  }

  private static ResponseEntity<ApiResponse<ApprovalDecisionView>> failure(
      HttpStatus status,
      String code,
      String message,
      ExportApprovalDecisionResult result) {
    return ResponseEntity.status(status)
        .body(
            ApiResponse.failure(
                code, message, false, Map.of("outcome", result.outcome().name())));
  }
}
