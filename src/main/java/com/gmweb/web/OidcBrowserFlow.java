package com.gmweb.web;

import com.gmweb.security.AuthRateLimiter;
import com.gmweb.service.MfaService.LoginFailure;
import com.gmweb.service.MfaSignInService;
import com.gmweb.service.OidcAccountLinks;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.io.Serializable;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

/** Converts a Spring-verified OIDC identity into a local session and retains the local MFA policy. */
@Component
@ConditionalOnProperty(name = "app.auth.oidc.enabled", havingValue = "true")
public class OidcBrowserFlow implements AuthenticationSuccessHandler {
  private static final String PENDING = OidcBrowserFlow.class.getName() + ".mfa";
  private static final String LOGIN = "/login?oidc=";
  private static final long CHALLENGE_SECONDS = 120;

  private record Pending(long tenant, long user, long link, long generation, long deadline) implements Serializable {}

  private final OidcAccountLinks links;
  private final MfaSignInService signIn;
  private final AuthSessionResponses responses;
  private final AuthRateLimiter limiter;

  OidcBrowserFlow(OidcAccountLinks links, MfaSignInService signIn, AuthSessionResponses responses, AuthRateLimiter limiter) {
    this.links = links;
    this.signIn = signIn;
    this.responses = responses;
    this.limiter = limiter;
  }

  @Override
  public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response, Authentication authentication)
      throws IOException {
    try {
      if (!(authentication instanceof OAuth2AuthenticationToken token) || !"gmweb".equals(token.getAuthorizedClientRegistrationId())
          || !(token.getPrincipal() instanceof OidcUser principal) || principal.getIssuer() == null) {
        fail(request, response);
        return;
      }
      var identity = links.resolve(principal.getIssuer().toString(), principal.getSubject());
      var result = signIn.completeOidc(identity, null, false);
      clear(request);
      if (result.failure() == LoginFailure.MFA_REQUIRED) {
        var session = request.getSession(true);
        session.setMaxInactiveInterval((int) CHALLENGE_SECONDS);
        session.setAttribute(PENDING, new Pending(identity.user().getTenantId(), identity.user().getId(), identity.link().id(),
            identity.link().generation(), Instant.now().getEpochSecond() + CHALLENGE_SECONDS));
        redirect(response, "mfa");
      } else if (result.session() != null) {
        responses.setSessionCookie(result.session(), response);
        redirect(response, "complete");
      } else {
        redirect(response, "failed");
      }
    } catch (BadCredentialsException | IllegalArgumentException denied) {
      fail(request, response);
    }
  }

  public void fail(HttpServletRequest request, HttpServletResponse response) throws IOException {
    clear(request);
    redirect(response, "failed");
  }

  private static void redirect(HttpServletResponse response, String outcome) {
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Location", LOGIN + outcome);
    response.setStatus(HttpServletResponse.SC_FOUND);
  }

  void requireChallenge(HttpServletRequest request) {
    pending(request.getSession(false));
  }

  ApiResponse<AuthSessionResponses.LoginResponse> complete(HttpServletRequest request, HttpServletResponse response, String code) {
    HttpSession session = request.getSession(false);
    Pending challenge = pending(session);
    synchronized (challenge) {
      if (pending(session) != challenge) throw unavailable();
      String key = "mfa:oidc:" + challenge.tenant + ":" + challenge.user;
      if (!limiter.allow(key)) throw unavailable();
      var identity = links.resume(challenge.tenant, challenge.user, new OidcAccountLinks.SessionLink(challenge.link, challenge.generation));
      var result = signIn.completeOidc(identity, code, true);
      if (result.failure() != null) {
        if (result.failure() == LoginFailure.MFA_INVALID) limiter.recordFailure(key);
        throw new MfaLoginException(result.failure());
      }
      limiter.reset(key);
      clear(request);
      return responses.respond(result.session(), response);
    }
  }

  private static Pending pending(HttpSession session) {
    try {
      if (session != null && session.getAttribute(PENDING) instanceof Pending challenge
          && Instant.now().getEpochSecond() < challenge.deadline) return challenge;
    } catch (IllegalStateException consumed) {
      throw unavailable();
    }
    throw unavailable();
  }

  private static BadCredentialsException unavailable() {
    return new BadCredentialsException("Enterprise sign-in session is unavailable");
  }

  private static void clear(HttpServletRequest request) {
    SecurityContextHolder.clearContext();
    HttpSession session = request.getSession(false);
    if (session != null) session.invalidate();
  }
}
