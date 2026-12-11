package com.gmweb.service;

import com.gmweb.model.RefreshToken;
import com.gmweb.model.User;
import com.gmweb.repo.RefreshTokenRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class RefreshSessionService {
  public record Session(User user, String refreshToken, Instant mfaVerifiedAt, OidcAccountLinks.SessionLink oidcLink) {}
  private final RefreshTokenRepository tokens;
  private final long refreshDays;
  private final MfaService mfa;
  private final OidcAccountLinks oidc;

  public RefreshSessionService(RefreshTokenRepository tokens, MfaService mfa, OidcAccountLinks oidc,
      @Value("${app.auth.refresh-days:30}") long refreshDays) {
    this.tokens = tokens;
    this.mfa = mfa;
    this.oidc = oidc;
    this.refreshDays = refreshDays;
  }

  @Transactional
  public Session create(User user) {
    return create(user, null);
  }

  @Transactional
  public Session create(User user, Instant mfaVerifiedAt) {
    return create(user, mfaVerifiedAt, null);
  }

  @Transactional
  public Session create(User user, Instant mfaVerifiedAt, OidcAccountLinks.SessionLink oidcLink) {
    // JWTs and the refresh-token column both store proof times at second precision.
    Instant proof = mfaVerifiedAt == null ? null : Instant.ofEpochSecond(mfaVerifiedAt.getEpochSecond());
    String raw = UUID.randomUUID() + "." + UUID.randomUUID();
    RefreshToken token = new RefreshToken();
    token.setUser(user);
    token.setTenantId(user.getTenantId());
    token.setTokenHash(hash(raw));
    token.setExpiresAt(LocalDateTime.now().plusDays(refreshDays));
    token.setMfaVerifiedAt(proof);
    if (oidcLink != null) {
      token.setOidcLinkId(oidcLink.id());
      token.setOidcLinkGeneration(oidcLink.generation());
    }
    tokens.save(token);
    return new Session(user, raw, proof, oidcLink);
  }

  @Transactional
  public Session rotate(String raw) {
    if (raw == null || raw.isBlank()) throw invalidToken();
    RefreshToken token = tokens.findForRotation(hash(raw)).orElseThrow(this::invalidToken);
    User user = token.getUser();
    OidcAccountLinks.SessionLink oidcLink = oidcLink(token);
    if (!token.active() || !user.isEnabled() || !user.getTenantId().equals(token.getTenantId())
        || user.getLockedUntil() != null && user.getLockedUntil().isAfter(LocalDateTime.now())
        || (token.getMfaVerifiedAt() == null && mfa.requiresProof(user))
        || (oidcLink != null && !oidc.active(user, oidcLink))) {
      throw invalidToken();
    }
    token.setRevokedAt(LocalDateTime.now());
    tokens.save(token);
    return create(user, token.getMfaVerifiedAt(), oidcLink);
  }

  @Transactional
  public void revoke(String raw) {
    if (raw == null || raw.isBlank()) return;
    tokens.findForRotation(hash(raw)).ifPresent(token -> {
      token.setRevokedAt(LocalDateTime.now());
      tokens.save(token);
    });
  }

  private BadCredentialsException invalidToken() {
    return new BadCredentialsException("Invalid refresh token");
  }

  private OidcAccountLinks.SessionLink oidcLink(RefreshToken token) {
    Long id = token.getOidcLinkId(), generation = token.getOidcLinkGeneration();
    if (id == null && generation == null) return null;
    if (id == null || generation == null) throw invalidToken();
    return new OidcAccountLinks.SessionLink(id, generation);
  }

  private static String hash(String value) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException(ex);
    }
  }
}
