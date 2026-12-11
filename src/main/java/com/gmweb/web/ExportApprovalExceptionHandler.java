package com.gmweb.web;

import com.gmweb.service.LegacyExportApprovalException;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Only legacy approve/reject failures are reclassified; other export routes stay unchanged. */
@RestControllerAdvice(assignableTypes = ExportController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ExportApprovalExceptionHandler {
  @ExceptionHandler(LegacyExportApprovalException.class)
  public ResponseEntity<ApiResponse<Void>> approvalFailure(LegacyExportApprovalException failure) {
    var reason = failure.reason();
    return ResponseEntity.status(status(reason))
        .body(ApiResponse.failure(code(reason), message(reason), false, Map.of("outcome", reason.name())));
  }

  private static HttpStatus status(LegacyExportApprovalException.Reason reason) {
    return switch (reason) {
      case NOT_FOUND -> HttpStatus.NOT_FOUND;
      case SELF_APPROVAL -> HttpStatus.BAD_REQUEST;
      case CONFLICT, EXPIRED -> HttpStatus.CONFLICT;
      case STATE_INCONSISTENT -> HttpStatus.INTERNAL_SERVER_ERROR;
    };
  }

  private static String code(LegacyExportApprovalException.Reason reason) {
    return switch (reason) {
      case NOT_FOUND -> "LEGACY_APPROVAL_NOT_FOUND";
      case SELF_APPROVAL -> "VALIDATION_ERROR";
      case CONFLICT -> "LEGACY_APPROVAL_CONFLICT";
      case EXPIRED -> "LEGACY_APPROVAL_EXPIRED";
      case STATE_INCONSISTENT -> "LEGACY_APPROVAL_STATE_INCONSISTENT";
    };
  }

  private static String message(LegacyExportApprovalException.Reason reason) {
    return switch (reason) {
      case NOT_FOUND -> "Legacy export approval not found";
      case SELF_APPROVAL -> "Requester cannot approve own export";
      case CONFLICT -> "Legacy export approval changed; refresh its current state before deciding";
      case EXPIRED -> "Legacy export approval has expired";
      case STATE_INCONSISTENT -> "Legacy export approval state is inconsistent";
    };
  }
}
