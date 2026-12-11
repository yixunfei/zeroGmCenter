package com.gmweb.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.server.RequestPath;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/** Uses MVC's segment decoding: plus stays plus and encoded separators cannot create segments. */
public final class LegacyApprovalReadRequestMatcher implements RequestMatcher {
  public static final LegacyApprovalReadRequestMatcher INSTANCE = new LegacyApprovalReadRequestMatcher();
  private static final List<PathPattern> PATHS = List.of(
      PathPatternParser.defaultInstance.parse("/api/legacy-export-approvals/pending"),
      PathPatternParser.defaultInstance.parse("/api/legacy-export-approvals/items/{exportId}"),
      PathPatternParser.defaultInstance.parse("/api/scheduled-jobs/{jobId}/runs/{runId}/export-approval"));
  private LegacyApprovalReadRequestMatcher() {}
  @Override public boolean matches(HttpServletRequest request) {
    if (!"GET".equals(request.getMethod())) return false;
    String uri = request.getRequestURI();
    String context = request.getContextPath();
    if (uri == null || context == null || !uri.startsWith(context)) return false;
    var path = RequestPath.parse(uri, context).pathWithinApplication();
    return PATHS.stream().anyMatch(pattern -> pattern.matches(path));
  }
}
