package com.gmweb.security;

import com.gmweb.web.ScheduledUnknownResolveErrorMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Exists only inside the security chain, outside JWT, tenant and scope. */
public final class LegacyManualResolveFilterBoundary extends OncePerRequestFilter {
  private final ScheduledUnknownResolveErrorMapper mapper;
  public LegacyManualResolveFilterBoundary(ScheduledUnknownResolveErrorMapper mapper) { this.mapper = mapper; }
  @Override protected boolean shouldNotFilter(HttpServletRequest request) {
    return !LegacyManualResolveRequestMatcher.INSTANCE.matches(request);
  }
  @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String trace=TenantContext.traceId();
    try {
      chain.doFilter(request, response);
    } catch (RuntimeException | ServletException failure) {
      Throwable actual = mapper.unwrap(failure);
      if (response.isCommitted() || actual instanceof IOException || actual instanceof Error
          || (actual instanceof ServletException && actual.getClass() != ServletException.class)
          || (failure instanceof ServletException && failure.getClass() != ServletException.class)) throw failure;
      var result = mapper.classify(failure, SecurityContextHolder.getContext().getAuthentication(), false);
      TenantContext.setTrace(trace);
      ScheduledUnknownResolveErrorMapper.write(response, result.status(), result.code(), result.message());
    } finally {
      SecurityContextHolder.clearContext();
      TenantContext.clear();
    }
  }
}
