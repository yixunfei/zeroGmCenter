package com.gmweb.web;

import com.gmweb.datasource.SourceReadFailure;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Maps failures onto the stable error codes in roadmap section 5. Stack traces and
 * credential material never reach the client.
 */
@RestControllerAdvice
public class OperationExceptionHandler {

  @ExceptionHandler(BadCredentialsException.class)
  @ResponseStatus(HttpStatus.UNAUTHORIZED)
  ApiResponse<Void> invalidCredentials(BadCredentialsException ex) {
    return ApiResponse.failure("AUTH_INVALID_CREDENTIALS", "Invalid credentials", false);
  }

  @ExceptionHandler(AuthenticationException.class)
  @ResponseStatus(HttpStatus.UNAUTHORIZED)
  ApiResponse<Void> unauthorized(AuthenticationException ex) {
    return ApiResponse.failure("AUTH_UNAUTHORIZED", "Authentication required", false);
  }

  @ExceptionHandler(MfaLoginException.class)
  @ResponseStatus(HttpStatus.UNAUTHORIZED)
  ApiResponse<Void> mfaChallenge(MfaLoginException ex) {
    return ApiResponse.failure(ex.failure().name(), ex.getMessage(), false);
  }

  @ExceptionHandler(com.gmweb.security.MfaStepUpRequiredException.class)
  @ResponseStatus(HttpStatus.FORBIDDEN)
  ApiResponse<Void> mfaStepUp(com.gmweb.security.MfaStepUpRequiredException ex) {
    return ApiResponse.failure("MFA_STEP_UP_REQUIRED", ex.getMessage(), false);
  }

  @ExceptionHandler(AccessDeniedException.class)
  @ResponseStatus(HttpStatus.FORBIDDEN)
  ApiResponse<Void> forbidden(AccessDeniedException ex) {
    return ApiResponse.failure("FORBIDDEN", "Permission denied", false);
  }

  @ExceptionHandler(OperationConflictException.class)
  @ResponseStatus(HttpStatus.CONFLICT)
  ApiResponse<Void> conflict(OperationConflictException ex) {
    return ApiResponse.failure("IDEMPOTENCY_CONFLICT", ex.getMessage(), false);
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  ApiResponse<Void> invalidBody(MethodArgumentNotValidException ex) {
    Map<String, String> fields = new LinkedHashMap<>();
    ex.getBindingResult().getFieldErrors()
        .forEach(error -> fields.putIfAbsent(error.getField(), error.getDefaultMessage()));
    return ApiResponse.failure("VALIDATION_ERROR", "Request validation failed", false, fields);
  }

  @ExceptionHandler(IllegalArgumentException.class)
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  ApiResponse<Void> badRequest(IllegalArgumentException ex) {
    return ApiResponse.failure("VALIDATION_ERROR", ex.getMessage(), false);
  }

  @ExceptionHandler(IllegalStateException.class)
  @ResponseStatus(HttpStatus.CONFLICT)
  ApiResponse<Void> invalidState(IllegalStateException ex) {
    return ApiResponse.failure("INVALID_STATE", ex.getMessage(), false);
  }
  @ExceptionHandler(SourceReadFailure.class)
  ResponseEntity<ApiResponse<Void>> sourceReadFailure(SourceReadFailure failure) {
    return switch (failure.reason()) {
      case TIMEOUT -> ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
          .body(ApiResponse.failure("QUERY_TIMEOUT", failure.getMessage(), true));
      case PARTIAL -> ResponseEntity.status(HttpStatus.BAD_GATEWAY)
          .body(ApiResponse.failure("QUERY_PARTIAL_SOURCE", failure.getMessage(), true));
      case SCHEMA_DRIFT -> ResponseEntity.status(HttpStatus.CONFLICT)
          .body(ApiResponse.failure("QUERY_SCHEMA_DRIFT", failure.getMessage(), true));
    };
  }

  @ExceptionHandler(MissingRequestHeaderException.class)
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  ApiResponse<Void> missingHeader(MissingRequestHeaderException ex) {
    return ApiResponse.failure("VALIDATION_ERROR", "Missing required header: " + ex.getHeaderName(), false);
  }

  @ExceptionHandler(MissingServletRequestParameterException.class)
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  ApiResponse<Void> missingParameter(MissingServletRequestParameterException ex) {
    return ApiResponse.failure("VALIDATION_ERROR", "Missing required parameter: " + ex.getParameterName(), false);
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  ApiResponse<Void> unreadable(HttpMessageNotReadableException ex) {
    return ApiResponse.failure("VALIDATION_ERROR", "Request body could not be parsed", false);
  }

  @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class)
  @ResponseStatus(HttpStatus.CONFLICT)
  ApiResponse<Void> dataConflict(org.springframework.dao.DataIntegrityViolationException ex) {
    return ApiResponse.failure("DATA_CONFLICT", "Resource already exists", false);
  }

  @ExceptionHandler(Exception.class)
  @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
  ApiResponse<Void> internalError(Exception ex) {
    return ApiResponse.failure("INTERNAL_ERROR", "Internal server error", false);
  }
}
