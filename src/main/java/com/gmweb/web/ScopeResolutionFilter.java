package com.gmweb.web;

import com.gmweb.model.Tenant;
import com.gmweb.security.TenantContext;
import com.gmweb.security.LegacyApprovalReadRequestMatcher;
import com.gmweb.service.ScopeContextService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/** Resolves and validates the tenant game/environment scope. */
public class ScopeResolutionFilter extends OncePerRequestFilter {
  private final ScopeContextService scopes;

  public ScopeResolutionFilter(ScopeContextService scopes) {
    this.scopes = scopes;
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    if (TenantContext.get() == null) {
      chain.doFilter(request, response);
      return;
    }
    if (com.gmweb.security.LegacyManualResolveRequestMatcher.INSTANCE.matches(request)) {
      var tenant=scopes.findTenantForLegacyApprovalRead(TenantContext.require());
      if(tenant.isEmpty() || !tenant.get().acceptsRequests() || !tenant.get().acceptsWrites()) {
        ScheduledUnknownResolveErrorMapper.write(response,403,"FORBIDDEN","Permission denied");return;
      }
      chain.doFilter(request,response);return;
    }
    if (LegacyApprovalReadRequestMatcher.INSTANCE.matches(request)) {
      try {
        var tenant = scopes.findTenantForLegacyApprovalRead(TenantContext.require());
        if (tenant.isEmpty() || !tenant.get().acceptsRequests()) {
          ApiErrorWriter.write(response, 403, "FORBIDDEN", "Permission denied");
          return;
        }
        chain.doFilter(request, response);
      } finally {
        TenantContext.setGame(null);
        TenantContext.setEnvironment(null);
        TenantContext.setZone(null);
      }
      return;
    }
    try {
      long tenantId = TenantContext.require();
      Tenant tenant = scopes.loadTenant(tenantId);
      if (!tenant.acceptsRequests()) {
        ApiErrorWriter.write(response, 403, "FORBIDDEN", "Request is not available for this tenant");
        return;
      }
      var game = scopes.resolveGame(tenantId, request.getHeader("X-Game"));
      if (game != null) TenantContext.setGame(game.getId());
      var environment = scopes.resolveEnvironment(tenantId, game == null ? null : game.getId(),
          request.getHeader("X-Environment"));
      if (environment != null) TenantContext.setEnvironment(environment.getId());
      var zone = scopes.resolveZone(tenantId, request.getHeader("X-Zone"));
      if (zone != null) TenantContext.setZone(zone.getId());
      if (!tenant.acceptsWrites() && isWrite(request.getMethod())
          && !request.getRequestURI().equals("/api/admin/platform/tenant/state")) {
        ApiErrorWriter.write(response, 403, "FORBIDDEN", "Writes are disabled for this tenant");
        return;
      }
      chain.doFilter(request, response);
    } catch (IllegalArgumentException e) {
      ApiErrorWriter.write(response, 400, "VALIDATION_ERROR", "Invalid scope");
    } finally {
      TenantContext.setGame(null);
      TenantContext.setEnvironment(null);
      TenantContext.setZone(null);
    }
  }

  private boolean isWrite(String method) {
    return switch (method == null ? "" : method.toUpperCase(java.util.Locale.ROOT)) {
      case "POST", "PUT", "PATCH", "DELETE" -> true;
      default -> false;
    };
  }
}
