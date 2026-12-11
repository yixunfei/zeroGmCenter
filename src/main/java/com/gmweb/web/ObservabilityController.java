package com.gmweb.web;

import com.gmweb.service.MetricsService;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Operator observability endpoint with tenant-scoped metrics and SLO budget status. */
@RestController
@RequestMapping("/api/admin/observability")
public class ObservabilityController {
  private final MetricsService metrics;
  private final AuthorizationService authorization;

  public ObservabilityController(MetricsService metrics, AuthorizationService authorization) {
    this.metrics = metrics;
    this.authorization = authorization;
  }

  @GetMapping("/slo")
  public ApiResponse<Map<String, Object>> slo() {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), "dashboard:read");
    return ApiResponse.ok(metrics.snapshot(TenantContext.require()));
  }

  @PostMapping("/reset")
  public ApiResponse<Void> reset() {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), "dashboard:read");
    metrics.reset(TenantContext.require());
    return ApiResponse.ok(null);
  }
}
