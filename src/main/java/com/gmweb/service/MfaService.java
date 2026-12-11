package com.gmweb.service;

import com.gmweb.model.AdminMfaFactor;
import com.gmweb.model.User;
import com.gmweb.platform.SecretResolver;
import com.gmweb.repo.AdminMfaFactorRepository;
import com.gmweb.repo.RefreshTokenRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.AuthRateLimiter;
import com.gmweb.security.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Administrator multi-factor authentication (roadmap 4.8 / SEC-001).
 *
 * <p>Factors store a provider *reference*, never the seed itself, so a database dump does
 * not hand over an MFA seed. TOTP verification accepts one step of clock drift and is
 * required for privileged sessions when the tenant plan includes MFA.
 */
@Service
public class MfaService {
  private static final int DIGITS = 6;
  private static final int STEP_SECONDS = 30;
  private static final int WINDOW_STEPS = 1;

  private final AdminMfaFactorRepository factors;
  private final UserRepository users;
  private final SecretResolver enrollmentSecrets;
  private final AuditService audit;
  private final RefreshTokenRepository refreshTokens;
  private final MfaRecoveryCodes recoveryCodes;
  private final AuthRateLimiter limiter;
  private final boolean requiredForAdmins;
  private final String issuer;

  public MfaService(AdminMfaFactorRepository factors, UserRepository users,
      com.gmweb.platform.EnvSecretResolver enrollmentSecrets, AuditService audit, RefreshTokenRepository refreshTokens,
      MfaRecoveryCodes recoveryCodes, AuthRateLimiter limiter,
      @Value("${app.platform.mfa.required-for-admins:false}") boolean requiredForAdmins,
      @Value("${app.platform.mfa.issuer:GM Web}") String issuer) {
    this.factors = factors;
    this.users = users;
    this.enrollmentSecrets = enrollmentSecrets;
    this.audit = audit;
    this.refreshTokens = refreshTokens;
    this.recoveryCodes = recoveryCodes;
    this.limiter = limiter;
    this.requiredForAdmins = requiredForAdmins;
    this.issuer = issuer;
  }

  private long tenant() {
    return TenantContext.require();
  }

  public record Enrollment(String factorType, String reference, String otpauthUri, AdminMfaFactor factor) {}

  public enum LoginFailure { MFA_REQUIRED, MFA_INVALID, MFA_UNAVAILABLE }

  record Verification(Instant verifiedAt, LoginFailure failure) {}

  public List<AdminMfaFactor> factors() {
    return factors.findByTenantIdAndUserIdAndEnabledTrue(tenant(), currentUserId());
  }

  public boolean isRequired() {
    return requiredForAdmins;
  }

  public boolean hasActiveFactor() {
    return factors.findByTenantIdAndUserIdAndEnabledTrue(tenant(), currentUserId()).stream()
        .anyMatch(AdminMfaFactor::isConfirmed);
  }

  public long remainingRecoveryCodes() {
    return recoveryCodes.remaining(tenant(), currentUserId());
  }

  public boolean requiresProof(User user) {
    return requiredByPolicy(user) || factors.existsByTenantIdAndUserIdAndEnabledTrueAndConfirmedTrue(user.getTenantId(), user.getId());
  }

  private boolean requiredByPolicy(User user) {
    return requiredForAdmins && "ADMIN".equalsIgnoreCase(user.getRole());
  }

  /**
   * Starts enrollment. The returned reference must be populated in the environment (or
   * secret provider) before confirmation, which keeps the seed out of the database.
   */
  @Transactional
  public Enrollment enroll(String factorType, String label, String actor) {
    String type = totpType(factorType);
    User user = lockActor(actor);
    AdminMfaFactor factor = factors.findByTenantIdAndUserIdAndFactorType(tenant(), user.getId(), type)
        .orElseGet(AdminMfaFactor::new);
    if (factor.isEnabled() && factor.isConfirmed()) throw new IllegalArgumentException("MFA is already enrolled");
    factor.setTenantId(tenant());
    factor.setUserId(user.getId());
    factor.setFactorType(type);
    factor.setLabel(label);
    factor.setConfirmed(false);
    factor.setEnabled(true);
    String reference = factor.getSecretReference() == null
        ? "GMWEB_MFA_T" + tenant() + "_U" + user.getId() + "_" + type : factor.getSecretReference();
    factor.setSecretReference(reference);
    AdminMfaFactor saved = factors.save(factor);
    audit.record(actor, "MFA_ENROLLMENT_STARTED", type, "reference=" + reference);
    String otpauth = "otpauth://totp/" + encode(issuer + ":" + user.getUsername()) + "?secret=<provider:" + reference
        + ">&issuer=" + encode(issuer) + "&digits=" + DIGITS + "&period=" + STEP_SECONDS;
    return new Enrollment(type, reference, otpauth, saved);
  }

  /** Confirms enrollment by verifying a generated code against the configured seed. */
  @Transactional
  public AdminMfaFactor confirm(String factorType, String code, String actor) {
    String type = totpType(factorType);
    User user = lockActor(actor);
    AdminMfaFactor factor = factors.findByTenantIdAndUserIdAndFactorType(tenant(), user.getId(), type)
        .orElseThrow(() -> new IllegalArgumentException("Start MFA enrollment first"));
    if (!factor.isEnabled() || factor.isConfirmed()) throw new IllegalArgumentException("No pending MFA enrollment");
    requireFreshTotp(user, factor, code, Instant.now());
    factor.setConfirmed(true);
    AdminMfaFactor saved = factors.save(factor);
    invalidateSessions(user);
    audit.record(actor, "MFA_ENROLLED", type, "confirmed=true");
    return saved;
  }

  /** Called on the authenticated user's locked row inside the sign-in transaction. */
  Verification verifySignIn(User user, String code) {
    List<AdminMfaFactor> active = factors.findByTenantIdAndUserIdAndEnabledTrue(user.getTenantId(), user.getId())
        .stream().filter(AdminMfaFactor::isConfirmed).toList();
    if (active.isEmpty()) {
      if (!requiredByPolicy(user)) return new Verification(null, null);
      return denied(user, LoginFailure.MFA_UNAVAILABLE);
    }
    if (code == null || code.isBlank()) return new Verification(null, LoginFailure.MFA_REQUIRED);
    Instant now = Instant.now();
    if (MfaRecoveryCodes.looksLikeRecoveryCode(code)) {
      if (!recoveryCodes.consume(user, code, now)) return denied(user, LoginFailure.MFA_INVALID);
      audit.record(user.getUsername(), "MFA_RECOVERY_USED", user.getId().toString(), "single-use recovery code consumed");
      return new Verification(now, null);
    }
    var factor = active.stream().filter(item -> AdminMfaFactor.TOTP.equals(item.getFactorType())).findFirst().orElse(null);
    if (factor == null) return denied(user, LoginFailure.MFA_UNAVAILABLE);
    try {
      if (!consume(factor, code, now)) return denied(user, LoginFailure.MFA_INVALID);
    } catch (IllegalArgumentException | IllegalStateException unavailable) {
      return denied(user, LoginFailure.MFA_UNAVAILABLE);
    }
    audit.record(user.getUsername(), "MFA_VERIFIED", user.getId().toString(), "factor=TOTP");
    return new Verification(now, null);
  }

  @Transactional
  public AdminMfaFactor disable(String factorType, String code, String actor) {
    String type = totpType(factorType);
    User user = lockActor(actor);
    if (requiredByPolicy(user)) throw new IllegalArgumentException("MFA is required by policy");
    AdminMfaFactor factor = factors.findByTenantIdAndUserIdAndFactorType(tenant(), user.getId(), type)
        .orElseThrow(() -> new IllegalArgumentException("MFA factor does not exist"));
    Instant now = Instant.now();
    if (factor.isEnabled() && factor.isConfirmed()) requireFreshTotp(user, factor, code, now);
    factor.setEnabled(false);
    factor.setConfirmed(false);
    AdminMfaFactor saved = factors.save(factor);
    recoveryCodes.revoke(user, now);
    invalidateSessions(user);
    audit.record(actor, "MFA_DISABLED", type, "enabled=false");
    return saved;
  }

  @Transactional
  public List<String> replaceRecoveryCodes(String code, String actor) {
    User user = lockActor(actor);
    Instant now = Instant.now();
    requireFreshTotp(user, activeTotp(user), code, now);
    List<String> issued = recoveryCodes.replace(user, now);
    audit.record(actor, "MFA_RECOVERY_CODES_REPLACED", user.getId().toString(), "issued=" + issued.size());
    return issued;
  }

  @Transactional
  public void revokeRecoveryCodes(String code, String actor) {
    User user = lockActor(actor);
    Instant now = Instant.now();
    requireFreshTotp(user, activeTotp(user), code, now);
    recoveryCodes.revoke(user, now);
    audit.record(actor, "MFA_RECOVERY_CODES_REVOKED", user.getId().toString(), "unused codes revoked");
  }

  private AdminMfaFactor activeTotp(User user) {
    return factors.findByTenantIdAndUserIdAndFactorType(user.getTenantId(), user.getId(), AdminMfaFactor.TOTP)
        .filter(factor -> factor.isEnabled() && factor.isConfirmed())
        .orElseThrow(() -> new IllegalArgumentException("An active authenticator is required"));
  }

  private void requireFreshTotp(User user, AdminMfaFactor factor, String code, Instant now) {
    String key = "mfa:factor:" + user.getTenantId() + ":" + user.getId();
    if (!limiter.allow(key)) throw new IllegalArgumentException("MFA attempts exceeded, try again later");
    if (!consume(factor, code, now)) {
      limiter.recordFailure(key);
      throw new IllegalArgumentException("A fresh MFA code is required");
    }
    limiter.reset(key);
  }

  private Verification denied(User user, LoginFailure failure) {
    audit.record(user.getUsername(), "MFA_CHALLENGE_FAILED", user.getId().toString(), "reason=" + failure.name());
    return new Verification(null, failure);
  }

  /** Checks and consumes one TOTP time step while the user row is locked. */
  private boolean consume(AdminMfaFactor factor, String code, Instant now) {
    if (code == null || !code.matches("\\d{6}")) return false;
    String secret = enrollmentSecrets.resolve(factor.getSecretReference());
    long counter = now.getEpochSecond() / STEP_SECONDS;
    for (int offset = -WINDOW_STEPS; offset <= WINDOW_STEPS; offset++) {
      long step = counter + offset;
      if (factor.getLastAcceptedCounter() != null && step <= factor.getLastAcceptedCounter()) continue;
      if (MessageDigest.isEqual(code.getBytes(StandardCharsets.US_ASCII), totp(secret, step).getBytes(StandardCharsets.US_ASCII))) {
        factor.setLastAcceptedCounter(step);
        factor.setLastUsedAt(now);
        return true;
      }
    }
    return false;
  }

  private User lockActor(String actor) {
    return users.findForAuthentication(actor).filter(User::isEnabled).filter(user -> user.getTenantId() == tenant())
        .orElseThrow(() -> new IllegalArgumentException("User does not exist"));
  }

  private void invalidateSessions(User user) {
    user.setPermissionVersion(user.getPermissionVersion() + 1);
    refreshTokens.revokeForUser(user.getId(), LocalDateTime.now());
  }

  private static String totpType(String factorType) {
    if (factorType != null && !AdminMfaFactor.TOTP.equalsIgnoreCase(factorType))
      throw new IllegalArgumentException("Unsupported MFA factor type");
    return AdminMfaFactor.TOTP;
  }

  private String totp(String base32Secret, long counter) {
    byte[] key = decodeBase32(base32Secret);
    byte[] data = new byte[8];
    for (int i = 7; i >= 0; i--) {
      data[i] = (byte) (counter & 0xff);
      counter >>= 8;
    }
    try {
      Mac mac = Mac.getInstance("HmacSHA1");
      mac.init(new SecretKeySpec(key, "HmacSHA1"));
      byte[] hash = mac.doFinal(data);
      int offset = hash[hash.length - 1] & 0x0f;
      int binary = ((hash[offset] & 0x7f) << 24) | ((hash[offset + 1] & 0xff) << 16)
          | ((hash[offset + 2] & 0xff) << 8) | (hash[offset + 3] & 0xff);
      int otp = binary % (int) Math.pow(10, DIGITS);
      return String.format(Locale.ROOT, "%0" + DIGITS + "d", otp);
    } catch (Exception e) {
      throw new IllegalStateException("TOTP could not be computed", e);
    }
  }

  /** Generates a base32 seed; used by the CLI and tests to provision a factor reference. */
  public static String generateSecret() {
    byte[] random = new byte[20];
    new SecureRandom().nextBytes(random);
    return encodeBase32(random);
  }

  private static byte[] decodeBase32(String value) {
    String normalized = value.replace("=", "").replace(" ", "").toUpperCase(Locale.ROOT);
    String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    int bits = 0;
    int buffer = 0;
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    for (char c : normalized.toCharArray()) {
      int index = alphabet.indexOf(c);
      if (index < 0) throw new IllegalArgumentException("MFA secret is not valid base32");
      buffer = (buffer << 5) | index;
      bits += 5;
      if (bits >= 8) {
        out.write((buffer >> (bits - 8)) & 0xff);
        bits -= 8;
      }
    }
    return out.toByteArray();
  }

  private static String encodeBase32(byte[] data) {
    String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    StringBuilder builder = new StringBuilder();
    int bits = 0;
    int buffer = 0;
    for (byte b : data) {
      buffer = (buffer << 8) | (b & 0xff);
      bits += 8;
      while (bits >= 5) {
        builder.append(alphabet.charAt((buffer >> (bits - 5)) & 31));
        bits -= 5;
      }
    }
    if (bits > 0) builder.append(alphabet.charAt((buffer << (5 - bits)) & 31));
    return builder.toString();
  }

  private String encode(String value) {
    return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private Long currentUserId() {
    String actor = TenantContext.actor();
    if (actor == null) throw new IllegalStateException("Authenticated user is required");
    return users.findByUsernameAndTenantId(actor, tenant())
        .map(User::getId)
        .orElseThrow(() -> new IllegalArgumentException("User does not exist"));
  }
}
