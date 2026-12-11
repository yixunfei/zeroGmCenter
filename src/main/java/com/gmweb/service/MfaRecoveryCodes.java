package com.gmweb.service;

import com.gmweb.model.MfaRecoveryCode;
import com.gmweb.model.User;
import com.gmweb.repo.MfaRecoveryCodeRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.springframework.stereotype.Component;

/** Generates hashed, one-time recovery codes; mutating callers hold the account row lock. */
@Component
class MfaRecoveryCodes {
  private static final int COUNT = 8;
  private static final SecureRandom RANDOM = new SecureRandom();
  private final MfaRecoveryCodeRepository codes;

  MfaRecoveryCodes(MfaRecoveryCodeRepository codes) {
    this.codes = codes;
  }

  List<String> replace(User user, Instant now) {
    revoke(user, now);
    List<String> issued = new ArrayList<>(COUNT);
    for (int index = 0; index < COUNT; index++) {
      byte[] random = new byte[16];
      RANDOM.nextBytes(random);
      String raw = "R-" + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
      var entry = new MfaRecoveryCode();
      entry.setTenantId(user.getTenantId());
      entry.setUserId(user.getId());
      entry.setCodeHash(hash(raw));
      entry.setCreatedAt(now);
      codes.save(entry);
      issued.add(raw);
    }
    return List.copyOf(issued);
  }

  boolean consume(User user, String raw, Instant now) {
    if (!looksLikeRecoveryCode(raw)) return false;
    return codes.findByTenantIdAndUserIdAndCodeHashAndConsumedAtIsNullAndRevokedAtIsNull(user.getTenantId(), user.getId(), hash(raw))
        .map(entry -> {
          entry.setConsumedAt(now);
          return true;
        }).orElse(false);
  }

  long remaining(long tenant, long user) {
    return codes.countByTenantIdAndUserIdAndConsumedAtIsNullAndRevokedAtIsNull(tenant, user);
  }

  void revoke(User user, Instant now) {
    codes.revokeUnused(user.getTenantId(), user.getId(), now);
  }

  static boolean looksLikeRecoveryCode(String raw) {
    return raw != null && raw.matches("R-[a-zA-Z0-9_-]{22}");
  }

  private static String hash(String raw) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.US_ASCII)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
