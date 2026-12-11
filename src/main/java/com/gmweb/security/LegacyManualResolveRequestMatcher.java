package com.gmweb.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.server.RequestPath;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/** Uses MVC's segment decoding: plus stays plus and encoded separators cannot create segments. */
public final class LegacyManualResolveRequestMatcher implements RequestMatcher {
  public static final LegacyManualResolveRequestMatcher INSTANCE = new LegacyManualResolveRequestMatcher();
  private static final List<PathPattern> PATHS = List.of(
      PathPatternParser.defaultInstance.parse("/api/scheduled-jobs/runs/{runId}/resolve"));
  private LegacyManualResolveRequestMatcher() {}
  @Override public boolean matches(HttpServletRequest request) {
    if (!"POST".equals(request.getMethod())) return false;
    String uri = request.getRequestURI();
    String context = request.getContextPath();
    if (uri == null || context == null || !uri.startsWith(context)) return false;
    var path = RequestPath.parse(uri, context).pathWithinApplication();
    return PATHS.stream().anyMatch(pattern -> pattern.matches(path));
  }
}
