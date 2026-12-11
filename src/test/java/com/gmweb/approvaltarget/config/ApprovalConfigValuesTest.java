package com.gmweb.approvaltarget.config;

import static com.gmweb.approvaltarget.config.ApprovalConfigValues.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ApprovalConfigValuesTest {
  static ConfigCandidate candidate() {
    return new ConfigCandidate(42, 7, "target-a", "PRIVATE_WEBHOOK", "https://notify.example.invalid/hook",
        "notify.example.invalid", 443, "BEARER", "BEARER_V1", "secret-a", "s1", "proof-a", "p1",
        "network-a", "n1");
  }
  static ApprovalConfigFingerprint.Candidate fingerprintValue(String ref, String version) {
    return new ApprovalConfigFingerprint.Candidate(42, 7, ref, "PRIVATE_WEBHOOK",
        "https://notify.example.invalid/hook", "notify.example.invalid", 443, "BEARER", "BEARER_V1",
        "secret-a", version, "proof-a", "p1", "network-a", "n1");
  }
  @Test void fullValuesAreFrozenAssociatedAndComparedIncludingTombstones() {
    var c = candidate();
    var map = new HashMap<String, ConfigCandidate>(); map.put(c.targetRef(), c);
    var deleted = new HashSet<>(Set.of("deleted"));
    var b = new ConfigBinding(1, 42, true, "rev-1", "0".repeat(64), map, deleted);
    map.clear(); deleted.clear();
    assertEquals(c, b.candidates().get("target-a"));
    assertEquals(Set.of("deleted"), b.tombstones());
    assertThrows(UnsupportedOperationException.class, () -> b.candidates().clear());
    assertThrows(UnsupportedOperationException.class, () -> b.tombstones().clear());
    var equal = new ConfigBinding(1, 42, true, "rev-1", "0".repeat(64), Map.of(c.targetRef(), c), Set.of("deleted"));
    assertEquals(b, equal); assertEquals(b.hashCode(), equal.hashCode());
    assertNotEquals(b, new ConfigBinding(1, 42, true, "rev-1", "0".repeat(64), Map.of(c.targetRef(), c), Set.of()));
    var changed = new ConfigCandidate(42, 7, "target-a", "PRIVATE_WEBHOOK", "https://notify.example.invalid/other",
        "notify.example.invalid", 443, "BEARER", "BEARER_V1", "secret-a", "s1", "proof-a", "p1", "network-a", "n1");
    assertNotEquals(b, new ConfigBinding(1, 42, true, "rev-1", "0".repeat(64), Map.of(changed.targetRef(), changed), Set.of("deleted")));
    assertThrows(ConfigValueException.class, () -> new ConfigBinding(1, 42, true, "r", "0".repeat(64), Map.of("other", c), Set.of()));
    assertThrows(ConfigValueException.class, () -> new ConfigBinding(1, 42, true, "r", "0".repeat(64), Map.of(c.targetRef(), c), Set.of(c.targetRef())));
    assertEquals("ConfigBinding", b.toString()); assertEquals("ConfigCandidate", c.toString());
    var f = assertThrows(ConfigValueException.class, () -> new Present(null));
    assertEquals("CONFIG_INVALID", f.code()); assertEquals("CONFIG_INVALID", f.getMessage());
    assertNull(f.getCause()); assertEquals(0, f.getStackTrace().length); assertEquals(0, f.getSuppressed().length);
  }
  @Test void nonNullOptionalsAndBoundedTenantAndPartialCollections() {
    var p = new PartialCandidate(42, "ref", OptionalLong.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
        OptionalInt.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
        Optional.empty(), Optional.empty(), Optional.empty());
    var partials = new HashMap<String, PartialCandidate>(); partials.put("ref", p);
    var invalid = new Invalid(InvalidCode.STRUCTURE_INVALID, partials); partials.clear();
    assertEquals(p, invalid.partials().get("ref"));
    assertThrows(UnsupportedOperationException.class, () -> invalid.partials().clear());
    assertThrows(ConfigValueException.class, () -> new PartialCandidate(42, "ref", null, Optional.empty(), Optional.empty(),
        Optional.empty(), OptionalInt.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
        Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
    assertThrows(ConfigValueException.class, () -> new DecodedPublication(Map.of(43L,
        new DecodedTenant("scope", RefDomain.ALL_LEGAL_ROUTE_REFS_V1, invalid))));
    Map<Long, DecodedTenant> many = new HashMap<>();
    for (long i = 1; i <= 65; i++) many.put(i, new DecodedTenant("scope", RefDomain.ALL_LEGAL_ROUTE_REFS_V1, new Absent()));
    assertThrows(ConfigValueException.class, () -> new DecodedPublication(many));
  }
  @Test void fixedVectorsEveryFieldAndUnsignedUtf8Order() {
    var a = fingerprintValue("target-a", "s1");
    String original = ApprovalConfigFingerprint.compute(42, true, "rev-1", List.of(a));
    assertEquals("0dc58449c71ddaefa4d70c08271caf797679a27f6e318bc511f7172170eab705", original);
    var z = fingerprintValue("z", "s1"); var unicode = fingerprintValue("é", "s1");
    assertEquals("60f472e5c0492fd6bf5b313e52eafc6f36589ae7271d53f9af92113c05311683",
        ApprovalConfigFingerprint.compute(42, true, "rév", List.of(unicode, z)));
    assertEquals(ApprovalConfigFingerprint.compute(42, true, "rév", List.of(z, unicode)),
        ApprovalConfigFingerprint.compute(42, true, "rév", List.of(unicode, z)));
    // Build independent one-field variations of all 15 input fields.
    Object[] fields = {42L, 7L, "target-a", "PRIVATE_WEBHOOK", "https://notify.example.invalid/hook",
        "notify.example.invalid", 443, "BEARER", "BEARER_V1", "secret-a", "s1", "proof-a", "p1", "network-a", "n1"};
    for (int i = 0; i < fields.length; i++) {
      Object[] v = fields.clone(); v[i] = i == 0 || i == 1 ? 99L : i == 6 ? 8443 : v[i] + "x";
      var c = new ApprovalConfigFingerprint.Candidate((long)v[0], (long)v[1], (String)v[2], (String)v[3],
          (String)v[4], (String)v[5], (int)v[6], (String)v[7], (String)v[8], (String)v[9], (String)v[10],
          (String)v[11], (String)v[12], (String)v[13], (String)v[14]);
      assertNotEquals(original, ApprovalConfigFingerprint.compute(42, true, "rev-1", List.of(c)), "field " + i);
    }
    assertNotEquals(original, ApprovalConfigFingerprint.compute(42, true, "rev-1", List.of(fingerprintValue("target-a", "s2"))));
  }
}
