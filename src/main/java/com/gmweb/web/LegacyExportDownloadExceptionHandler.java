package com.gmweb.web;

import com.gmweb.service.LegacyExportDownloadFactsException;
import com.gmweb.service.LegacyExportDownloadInfrastructureException;
import com.gmweb.service.LegacyExportDownloadPolicyException;
import com.gmweb.service.LegacyExportDownloadPreparationService;
import com.gmweb.service.LegacyExportDownloadReceiptService;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps only the typed failures of the legacy download entrypoints.
 *
 * <p>Scoped to {@link ExportController} so the global advice keeps its current meaning for every
 * other API: an unknown/cross-tenant locator remains 400 {@code VALIDATION_ERROR}; object-store
 * failures keep their existing mapping; a policy/facts/state failure gets the approved stable code.
 * Infrastructure failures are 500 {@code INTERNAL_ERROR} here, never the global
 * {@code IllegalStateException} 409 or a policy 403. Messages never echo fields, objects or tokens.
 */
@RestControllerAdvice(assignableTypes = ExportController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LegacyExportDownloadExceptionHandler {

  @ExceptionHandler(LegacyExportDownloadPolicyException.class)
  public ResponseEntity<ApiResponse<Void>> policy(LegacyExportDownloadPolicyException failure) {
    return switch (failure.reason()) {
      case DOWNLOAD_REVALIDATION_DENIED -> response(
          HttpStatus.FORBIDDEN,
          "DOWNLOAD_REVALIDATION_DENIED",
          "Download is not permitted under the current policy");
      case DOWNLOAD_REGENERATION_REQUIRED -> response(
          HttpStatus.CONFLICT,
          "DOWNLOAD_REGENERATION_REQUIRED",
          "Export must be regenerated under the current policy; request a new export");
      case DOWNLOAD_DEFINITION_INVALID -> response(
          HttpStatus.CONFLICT,
          "DOWNLOAD_DEFINITION_INVALID",
          "Export definition cannot be interpreted; request a new export");
    };
  }

  @ExceptionHandler(LegacyExportDownloadFactsException.class)
  public ResponseEntity<ApiResponse<Void>> facts(LegacyExportDownloadFactsException failure) {
    return switch (failure.reason()) {
      case DOWNLOAD_FACTS_REQUIRED -> response(
          HttpStatus.CONFLICT,
          "DOWNLOAD_FACTS_REQUIRED",
          "Export facts are missing; request a new export");
      case DOWNLOAD_FACTS_INVALID -> response(
          HttpStatus.CONFLICT,
          "DOWNLOAD_FACTS_INVALID",
          "Export facts cannot be verified; request a new export");
    };
  }

  @ExceptionHandler({
    LegacyExportDownloadPreparationService.NotReady.class,
    LegacyExportDownloadPreparationService.TokenExpired.class,
    LegacyExportDownloadReceiptService.Changed.class,
    LegacyExportDownloadReceiptService.TokenExpired.class
  })
  public ResponseEntity<ApiResponse<Void>> invalidState(IllegalStateException failure) {
    return response(HttpStatus.CONFLICT, "INVALID_STATE", failure.getMessage());
  }

  @ExceptionHandler(LegacyExportDownloadInfrastructureException.class)
  public ResponseEntity<ApiResponse<Void>> infrastructure(
      LegacyExportDownloadInfrastructureException failure) {
    return response(
        HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Internal server error");
  }

  private static ResponseEntity<ApiResponse<Void>> response(
      HttpStatus status, String code, String message) {
    return ResponseEntity.status(status).body(ApiResponse.failure(code, message, false));
  }
}
