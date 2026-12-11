package com.gmweb.queryexecution.approval;

import com.gmweb.queryexecution.approval.query.ApprovalQueryException;
import com.gmweb.queryexecution.approval.query.ApprovalQueryException.Reason;
import com.gmweb.web.ApiResponse;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 只读审批路由的异常映射（R3 §2.5、§4.3）。
 *
 * <p>只作用于 {@link DatasetApprovalController}，并先于全局 advice 匹配，避免
 * {@link ApprovalQueryException} 落入通用 {@code Exception} → 500，也避免路径/查询参数类型错误
 * 落入通用 500。消息与类别码固定，不回显任务 id、owner、spec/摘要内容、解析异常或堆栈；
 * 仓储、数据库与授权异常不在此收敛，继续按原有 500/403 语义传播。
 */
@RestControllerAdvice(assignableTypes = DatasetApprovalController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApprovalReadExceptionHandler {

  @ExceptionHandler(ApprovalQueryException.class)
  public ResponseEntity<ApiResponse<Void>> approvalFailure(ApprovalQueryException failure) {
    Reason reason = failure.reason();
    return ResponseEntity.status(status(reason))
        .body(
            ApiResponse.failure(
                code(reason), message(reason), false, Map.of("outcome", reason.name())));
  }

  /** 路径 id 或 query 参数无法转换为目标类型：400，而不是通用 advice 的 500。 */
  @ExceptionHandler(MethodArgumentTypeMismatchException.class)
  public ResponseEntity<ApiResponse<Void>> malformedParameter(
      MethodArgumentTypeMismatchException failure) {
    return ResponseEntity.badRequest()
        .body(ApiResponse.failure("VALIDATION_ERROR", "请求参数格式不正确", false));
  }

  private static HttpStatus status(Reason reason) {
    return switch (reason) {
      case NOT_FOUND -> HttpStatus.NOT_FOUND;
      case NOT_APPLICABLE, SCOPE_DISABLED -> HttpStatus.CONFLICT;
      case FACTS_CORRUPT -> HttpStatus.INTERNAL_SERVER_ERROR;
    };
  }

  private static String code(Reason reason) {
    return switch (reason) {
      case NOT_FOUND -> "APPROVAL_NOT_FOUND";
      case NOT_APPLICABLE -> "APPROVAL_NOT_APPLICABLE";
      case SCOPE_DISABLED -> "APPROVAL_SCOPE_DISABLED";
      case FACTS_CORRUPT -> "APPROVAL_FACTS_CORRUPT";
    };
  }

  private static String message(Reason reason) {
    return switch (reason) {
      case NOT_FOUND -> "审批任务不存在";
      case NOT_APPLICABLE -> "任务不在审批流程内";
      case SCOPE_DISABLED -> "任务所属游戏在当前租户不可用";
      case FACTS_CORRUPT -> "任务冻结事实无法读取";
    };
  }
}
