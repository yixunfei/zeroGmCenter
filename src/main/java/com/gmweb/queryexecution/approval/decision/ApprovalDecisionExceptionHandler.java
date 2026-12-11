package com.gmweb.queryexecution.approval.decision;

import com.gmweb.queryexecution.ExportApprovalDecisionInvariantException;
import com.gmweb.queryexecution.ExportApprovalDecisionUnavailableException;
import com.gmweb.web.ApiResponse;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 裁决 POST 路由的异常映射（R3 §2.5/§5.2/§6.2）。
 *
 * <p>只作用于 {@link DatasetApprovalDecisionController}，不改变既有 GET 详情/pending 的
 * 只读错误语义，也不修改全局 advice。错误码、消息与 retryable 固定；422 只给受控字段
 * 描述，403/404/409/500/503 只给受控 outcome/类别，不回显行内指纹、owner、过滤值、
 * 属性原值、SQL、异常消息或堆栈。仓储/数据库/授权异常继续走原有 500/403 语义。
 */
@RestControllerAdvice(assignableTypes = DatasetApprovalDecisionController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApprovalDecisionExceptionHandler {

  /** 必须在 IllegalStateException 父类匹配前表达 P-3 不可用。 */
  @ExceptionHandler(ExportApprovalDecisionUnavailableException.class)
  public ResponseEntity<ApiResponse<Void>> unavailable(
      ExportApprovalDecisionUnavailableException failure) {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(
            ApiResponse.failure(
                "APPROVAL_DECISION_UNAVAILABLE",
                "审批裁决当前不可用",
                false,
                Map.of("outcome", "UNAVAILABLE")));
  }

  @ExceptionHandler(ApprovalDecisionRequestException.class)
  public ResponseEntity<ApiResponse<Void>> invalidFingerprint(
      ApprovalDecisionRequestException failure) {
    String code =
        failure.kind() == ApprovalDecisionRequestException.Kind.REQUIRED
            ? "APPROVAL_FINGERPRINT_REQUIRED"
            : "APPROVAL_FINGERPRINT_INVALID";
    return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
        .body(
            ApiResponse.failure(
                code,
                failure.getMessage(),
                false,
                Map.of("approvalFingerprint", failure.fieldMessage())));
  }

  /** 路径 id 无法转换为 long：400，而不是通用 500。 */
  @ExceptionHandler(MethodArgumentTypeMismatchException.class)
  public ResponseEntity<ApiResponse<Void>> malformedParameter(
      MethodArgumentTypeMismatchException failure) {
    return ResponseEntity.badRequest()
        .body(ApiResponse.failure("VALIDATION_ERROR", "请求参数格式不正确", false));
  }

  /** 坏 JSON、非字符串字段、未知字段、重复字段或尾随内容：400。 */
  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<ApiResponse<Void>> unreadable(HttpMessageNotReadableException failure) {
    return ResponseEntity.badRequest()
        .body(ApiResponse.failure("VALIDATION_ERROR", "请求体格式不正确", false));
  }

  /** 内核非法审批轴/不可达不变量与 200 指纹不变量：固定 500，不返回异常消息或行值。 */
  @ExceptionHandler({
    ExportApprovalDecisionInvariantException.class,
    ApprovalDecisionInvariantException.class
  })
  public ResponseEntity<ApiResponse<Void>> invariant(IllegalStateException failure) {
    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
        .body(
            ApiResponse.failure(
                "APPROVAL_INVARIANT",
                "审批裁决状态不满足服务端不变量",
                false,
                Map.of("outcome", "INVARIANT")));
  }

  /** 非裁决不变量的 IllegalStateException：通用 500，不伪装成不变量，也不回显消息。 */
  @ExceptionHandler(IllegalStateException.class)
  public ResponseEntity<ApiResponse<Void>> unexpectedState(IllegalStateException failure) {
    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
        .body(ApiResponse.failure("INTERNAL_ERROR", "Internal server error", false));
  }
}
