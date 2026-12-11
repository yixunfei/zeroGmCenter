package com.gmweb.service;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class TenantApprovalTargetFingerprintTest {
  private static TenantApprovalTargetFingerprint.Candidate candidate(String ref, String version) {
    return new TenantApprovalTargetFingerprint.Candidate(42, 7, ref, "PRIVATE_WEBHOOK",
        "https://notify.example.invalid/hook", "notify.example.invalid", 443, "BEARER",
        "BEARER_V1", "secret-a", version, "proof-a", "p1", "network-a", "n1");
  }

  @Test void publicVectorAndSensitiveToVersion() {
    String digest = TenantApprovalTargetFingerprint.compute(42, true, "rev-1",
        List.of(candidate("target-a", "s1")));
    assertEquals("0dc58449c71ddaefa4d70c08271caf797679a27f6e318bc511f7172170eab705", digest);
    assertNotEquals(digest, TenantApprovalTargetFingerprint.compute(42, true, "rev-1",
        List.of(candidate("target-a", "s2"))));
    assertEquals("Candidate", candidate("target-a", "s1").toString());
  }

  @Test void inputOrderDoesNotChangeDigest() {
    var a = candidate("target-a", "s1");
    var b = candidate("target-b", "s1");
    assertEquals(TenantApprovalTargetFingerprint.compute(42, true, "rev-1", List.of(a, b)),
        TenantApprovalTargetFingerprint.compute(42, true, "rev-1", List.of(b, a)));
  }

  @Test void fingerprintEncodingRejectsMalformedUnicodeWithoutLeakingIt() {
    String malformed = "sensitive-marker" + (char) 0xd800;
    var failure = assertThrows(IllegalArgumentException.class,
        () -> TenantApprovalTargetFingerprint.compute(42, true, malformed, List.of(candidate("target-a", "s1"))));
    assertFalse(failure.toString().contains("sensitive-marker"));
    assertNull(failure.getCause());
    assertThrows(IllegalArgumentException.class, () -> TenantApprovalTargetFingerprint.compute(42, true, "v1",
        List.of(candidate("target-a", "s1"), candidate(malformed, "s1"))));
    var c = new TenantApprovalTargetFingerprint.Candidate(42, 7, "target-a", "PRIVATE_IM",
        "https://notify.example.invalid/hook", "notify.example.invalid", 443, "BEARER", "BEARER_V1",
        malformed, "s1", "proof-a", "p1", "network-a", "n1");
    assertThrows(IllegalArgumentException.class,
        () -> TenantApprovalTargetFingerprint.compute(42, true, "v1", List.of(c)));
  }
}
