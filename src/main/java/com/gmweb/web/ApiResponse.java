package com.gmweb.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gmweb.security.TenantContext;

/**
 * Unified response envelope (roadmap section 5).
 *
 * <p>`success/data/message/traceId` are always present; `error` appears only on failures
 * and carries a stable machine-readable `code`, an optional `retryable` flag and any
 * field-level errors.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiResponse<T>(boolean success, T data, String message, String traceId, ApiError error) {

  public record ApiError(String code, String details, Boolean retryable, Object fields) {}

  public static <T> ApiResponse<T> ok(T data) {
    return new ApiResponse<>(true, data, "OK", TenantContext.traceId(), null);
  }

  public static <T> ApiResponse<T> ok(T data, String message) {
    return new ApiResponse<>(true, data, message, TenantContext.traceId(), null);
  }

  public static <T> ApiResponse<T> failure(String code, String message, boolean retryable) {
    return new ApiResponse<>(false, null, message, TenantContext.traceId(), new ApiError(code, message, retryable, null));
  }

  public static <T> ApiResponse<T> failure(String code, String message, boolean retryable, Object fields) {
    return new ApiResponse<>(false, null, message, TenantContext.traceId(), new ApiError(code, message, retryable, fields));
  }
}
