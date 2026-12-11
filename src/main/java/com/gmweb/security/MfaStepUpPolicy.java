package com.gmweb.security;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Applies a freshness check to selected interactive approvals for MFA-authenticated sessions. */
@Component
public class MfaStepUpPolicy {
  static final String PROOF_ATTRIBUTE = MfaStepUpPolicy.class.getName() + ".verifiedAt";
  private final HttpServletRequest request;
  private final Duration maxAge;

  public MfaStepUpPolicy(HttpServletRequest request, @Value("${app.platform.mfa.step-up-max-age-seconds:300}") long seconds) {
    if (seconds < 30 || seconds > 3600) throw new IllegalArgumentException("MFA step-up freshness must be 30 to 3600 seconds");
    this.request = request;
    this.maxAge = Duration.ofSeconds(seconds);
  }

  public void requireRecent() {
    if (!(request.getAttribute(PROOF_ATTRIBUTE) instanceof Instant verifiedAt)) return;
    Instant now = Instant.now();
    if (verifiedAt.isAfter(now) || !now.isBefore(verifiedAt.plus(maxAge))) throw new MfaStepUpRequiredException();
  }
}
