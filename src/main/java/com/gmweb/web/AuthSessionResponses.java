package com.gmweb.web;

import com.gmweb.security.JwtService;
import com.gmweb.service.RefreshSessionService;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/** Delivers local sessions consistently after password or enterprise authentication. */
@Component
class AuthSessionResponses {
  static final String COOKIE = "refresh_token";
  record LoginResponse(String token, String username, String role, Long tenantId) {}

  private final JwtService jwt;
  private final boolean secure;
  private final Duration lifetime;

  AuthSessionResponses(JwtService jwt, @Value("${app.auth.cookie-secure:true}") boolean secure,
      @Value("${app.auth.refresh-days:30}") long days) {
    this.jwt = jwt;
    this.secure = secure;
    this.lifetime = Duration.ofDays(days);
  }

  ApiResponse<LoginResponse> respond(RefreshSessionService.Session session, HttpServletResponse response) {
    setSessionCookie(session, response);
    var user = session.user();
    return ApiResponse.ok(new LoginResponse(jwt.issue(user, session.mfaVerifiedAt(), session.oidcLink()),
        user.getUsername(), user.getRole(), user.getTenantId()));
  }

  void setSessionCookie(RefreshSessionService.Session session, HttpServletResponse response) {
    cookie(response, session.refreshToken(), lifetime);
  }

  void clearSessionCookie(HttpServletResponse response) {
    cookie(response, "", Duration.ZERO);
  }

  private void cookie(HttpServletResponse response, String value, Duration maxAge) {
    response.addHeader("Set-Cookie", ResponseCookie.from(COOKIE, value).httpOnly(true).secure(secure)
        .sameSite("Strict").maxAge(maxAge).path("/").build().toString());
  }
}
