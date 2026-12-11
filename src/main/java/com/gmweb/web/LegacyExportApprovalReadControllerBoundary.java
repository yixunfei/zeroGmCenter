package com.gmweb.web;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.ExceptionHandler;

public abstract class LegacyExportApprovalReadControllerBoundary {
  private final LegacyExportApprovalReadErrorMapper mapper;
  protected LegacyExportApprovalReadControllerBoundary(LegacyExportApprovalReadErrorMapper mapper) {
    this.mapper = mapper;
  }
  @ExceptionHandler(Exception.class)
  public final ResponseEntity<ApiResponse<Void>> readFailure(Exception failure) {
    return mapper.map(failure, SecurityContextHolder.getContext().getAuthentication());
  }
}
