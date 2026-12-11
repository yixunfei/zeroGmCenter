package com.gmweb.web;

import com.gmweb.security.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.slf4j.MDC;

import java.io.IOException;
import java.util.UUID;

/**
 * Establishes the correlation id used by responses, audit records, outbox rows and
 * OpenTelemetry spans. A client-supplied `X-Trace-Id` is echoed so browser and server
 * logs can be joined, but it is bounded and sanitized before use.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {
  public static final String HEADER = "X-Trace-Id";
  private static final int MAX_LENGTH = 64;

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String traceId = sanitize(request.getHeader(HEADER));
    TenantContext.setTrace(traceId);
    MDC.put("traceId", traceId);
    response.setHeader(HEADER, traceId);
    try {
      chain.doFilter(request, response);
    } finally {
      MDC.remove("traceId");
      TenantContext.setTrace(null);
    }
  }

  private String sanitize(String value) {
    if (value == null || value.isBlank()) return UUID.randomUUID().toString();
    String trimmed = value.trim();
    if (trimmed.length() > MAX_LENGTH || !trimmed.matches("[A-Za-z0-9._:-]+")) return UUID.randomUUID().toString();
    return trimmed;
  }
}
