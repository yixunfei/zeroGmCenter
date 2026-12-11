package com.gmweb.service;

import com.gmweb.model.User;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.TenantContext;
import java.time.LocalDateTime;
import java.util.Objects;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Issues a session only after completing the current account's sign-in policy. */
@Service
public class MfaSignInService {
  public record Result(RefreshSessionService.Session session, MfaService.LoginFailure failure) {}

  private final UserRepository users;
  private final MfaService mfa;
  private final RefreshSessionService sessions;
  private final OidcAccountLinks oidc;

  public MfaSignInService(UserRepository users, MfaService mfa, RefreshSessionService sessions, OidcAccountLinks oidc) {
    this.users = users;
    this.mfa = mfa;
    this.sessions = sessions;
    this.oidc = oidc;
  }

  @Transactional
  public Result complete(User passwordVerified, String code) {
    return complete(passwordVerified, code, false, null);
  }

  @Transactional
  public Result reverify(User authenticated, String code, OidcAccountLinks.SessionLink oidcLink) {
    return complete(authenticated, code, true, oidcLink);
  }

  @Transactional
  public Result completeOidc(OidcAccountLinks.LinkedUser identity, String code, boolean proofRequired) {
    return complete(identity.user(), code, proofRequired, identity.link());
  }

  private Result complete(User passwordVerified, String code, boolean proofRequired, OidcAccountLinks.SessionLink oidcLink) {
    User user = users.findForAuthentication(passwordVerified.getUsername())
        .filter(candidate -> Objects.equals(candidate.getId(), passwordVerified.getId())
            && Objects.equals(candidate.getTenantId(), passwordVerified.getTenantId())
            && candidate.getPermissionVersion() == passwordVerified.getPermissionVersion() && candidate.isEnabled()
            && Objects.equals(candidate.getPassword(), passwordVerified.getPassword())
            && (candidate.getLockedUntil() == null || !candidate.getLockedUntil().isAfter(LocalDateTime.now())))
        .orElseThrow(() -> new BadCredentialsException("Invalid credentials"));
    if (oidcLink != null && !oidc.active(user, oidcLink)) throw new BadCredentialsException("OIDC identity is unavailable");
    var previous = TenantContext.snapshot();
    try {
      TenantContext.clear();
      TenantContext.set(user.getTenantId());
      TenantContext.setActor(user.getUsername());
      TenantContext.setTrace(previous.traceId());
      var result = mfa.verifySignIn(user, code);
      if (result.failure() != null) return new Result(null, result.failure());
      if (proofRequired && result.verifiedAt() == null) return new Result(null, MfaService.LoginFailure.MFA_UNAVAILABLE);
      return new Result(sessions.create(user, result.verifiedAt(), oidcLink), null);
    } finally {
      previous.restore();
    }
  }
}
