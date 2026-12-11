package com.gmweb.web;

import com.gmweb.model.User;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.AuthRateLimiter;
import com.gmweb.security.JwtAuthenticationFilter;
import com.gmweb.service.AuthService;
import com.gmweb.service.RefreshSessionService;
import com.gmweb.service.MfaSignInService;
import com.gmweb.service.MfaService.LoginFailure;
import com.gmweb.web.AuthSessionResponses.LoginResponse;
import com.gmweb.security.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.util.Locale;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
  record LoginRequest(@NotBlank String username, @NotBlank String password, String tenantKey, @Size(max=128) String mfaCode) {}
  record ReverifyRequest(@NotBlank @Size(max=128) String code) {}
  record MeResponse(Long id, String username, String role, boolean enabled, Long tenantId, java.util.List<String> roles, java.util.List<String> permissions) {}
  private final AuthService auth;
  private final RefreshSessionService sessions;
  private final MfaSignInService signIn;
  private final UserRepository users;
  private final PasswordEncoder encoder;
  private final AuthSessionResponses responses;
  private final AuthRateLimiter limiter;
  private final com.gmweb.security.AuthorizationService authorization;

  public AuthController(AuthService auth, RefreshSessionService sessions, MfaSignInService signIn, UserRepository users, PasswordEncoder encoder,
      AuthSessionResponses responses, AuthRateLimiter limiter,
      com.gmweb.security.AuthorizationService authorization) {
    this.auth = auth;
    this.sessions = sessions;
    this.signIn = signIn;
    this.users = users;
    this.encoder = encoder;
    this.responses = responses;
    this.limiter = limiter;
    this.authorization = authorization;
  }

  @PostMapping("/login")
  public ApiResponse<LoginResponse> login(@Valid @RequestBody LoginRequest request,
      HttpServletRequest servletRequest, HttpServletResponse response) {
    String ipKey = "ip:" + servletRequest.getRemoteAddr();
    String userKey = "user:" + request.username().toLowerCase(Locale.ROOT);
    if (!limiter.allow(ipKey) || !limiter.allow(userKey)) throw new BadCredentialsException("Invalid credentials");
    try {
      User user = auth.authenticate(request.username(), request.password(), request.tenantKey(), encoder);
      var checked = signIn.complete(user, request.mfaCode());
      if (checked.failure() != null) {
        if (checked.failure() == LoginFailure.MFA_INVALID) {
          limiter.recordFailure(ipKey);
          limiter.recordFailure(userKey);
        }
        throw new MfaLoginException(checked.failure());
      }
      limiter.reset(ipKey);
      limiter.reset(userKey);
      return responses.respond(checked.session(), response);
    } catch (BadCredentialsException ex) {
      limiter.recordFailure(ipKey);
      limiter.recordFailure(userKey);
      throw ex;
    }
  }

  @PostMapping("/refresh")
  public ApiResponse<LoginResponse> refresh(@CookieValue(name = AuthSessionResponses.COOKIE, required = false) String raw,
      HttpServletResponse response) {
    return responses.respond(sessions.rotate(raw), response);
  }

  @PostMapping("/mfa/reverify")
  public ApiResponse<LoginResponse> reverify(@Valid @RequestBody ReverifyRequest request,
      Principal principal, HttpServletRequest servletRequest, HttpServletResponse response) {
    User user = users.findByUsernameAndTenantId(principal.getName(), TenantContext.require())
        .orElseThrow(() -> new BadCredentialsException("Invalid credentials"));
    String key = "mfa:verify:" + user.getTenantId() + ":" + user.getId();
    if (!limiter.allow(key)) throw new BadCredentialsException("Invalid credentials");
    var checked = signIn.reverify(user, request.code(), JwtAuthenticationFilter.oidcLink(servletRequest));
    if (checked.failure() != null) {
      if (checked.failure() == LoginFailure.MFA_INVALID) limiter.recordFailure(key);
      throw new MfaLoginException(checked.failure());
    }
    limiter.reset(key);
    return responses.respond(checked.session(), response);
  }

  @PostMapping({"/logout", "/revoke"})
  public ApiResponse<Void> logout(@CookieValue(name = AuthSessionResponses.COOKIE, required = false) String raw,
      HttpServletResponse response) {
    sessions.revoke(raw);
    responses.clearSessionCookie(response);
    return ApiResponse.ok(null);
  }

  @GetMapping("/me")
  public ApiResponse<MeResponse> me(Principal principal) {
    User user = users.findByUsernameAndTenantId(principal.getName(), TenantContext.require()).orElseThrow();
    return ApiResponse.ok(new MeResponse(user.getId(), user.getUsername(), user.getRole(), user.isEnabled(), user.getTenantId(),
        java.util.List.of(user.getRole()), authorization.grantedPermissions(
            org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication())));
  }

}
