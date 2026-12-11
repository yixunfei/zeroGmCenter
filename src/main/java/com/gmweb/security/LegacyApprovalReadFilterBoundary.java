package com.gmweb.security;

import com.gmweb.web.ApiErrorWriter;
import com.gmweb.web.LegacyExportApprovalReadErrorMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Exists only inside the security chain, outside JWT, tenant and scope. */
public final class LegacyApprovalReadFilterBoundary extends OncePerRequestFilter {
  private final LegacyExportApprovalReadErrorMapper mapper;
  public LegacyApprovalReadFilterBoundary(LegacyExportApprovalReadErrorMapper mapper) { this.mapper = mapper; }
  @Override protected boolean shouldNotFilter(HttpServletRequest request) {
    return !LegacyApprovalReadRequestMatcher.INSTANCE.matches(request);
  }
  @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    try {
      chain.doFilter(request, response);
    } catch (RuntimeException | ServletException failure) {
      Throwable actual = mapper.unwrap(failure);
      if (response.isCommitted() || actual instanceof IOException || actual instanceof Error
          || (failure instanceof ServletException && failure.getClass() != ServletException.class)) throw failure;
      var result = mapper.classify(failure, SecurityContextHolder.getContext().getAuthentication(), false);
      ApiErrorWriter.write(response, result.status(), result.code(), result.message());
    } finally {
      SecurityContextHolder.clearContext();
      TenantContext.clear();
    }
  }
}
