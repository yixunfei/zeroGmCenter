package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.config.ApprovalConfigValues.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStoreTest.BASE;

class ApprovalConfigStoreBudgetTest {
  private static final Lease LEASE = new Lease("lease", "instance", "boot", "trusted", BASE, BASE.plusSeconds(10));
  private static Root root(Map<Long, Scope> scopes, int payloadBytes) {
    return new Root(Kind.CONFIG, "source", "epoch", 1, "d1", null, scopes, Map.of(), LEASE,
        ConfigPayload.boundedCopy(new byte[payloadBytes]));
  }
  private static ConfigCandidate candidate(long tenant, String ref, boolean large) {
    String endpoint = "https://h.example/" + (large ? "x".repeat(480) : "hook");
    String r = large ? "密".repeat(128) : "r", v = large ? "版".repeat(64) : "v";
    return new ConfigCandidate(tenant, 7, ref, "PRIVATE_WEBHOOK", endpoint, "h.example", 443,
        "BEARER", "BEARER_V1", r, v, r, v, r, v);
  }
  private static Map<Long, Scope> presentScopes(int tenants, int count, boolean large, boolean extraTombstone) {
    Map<Long, Scope> result = new LinkedHashMap<>(); int remaining = count;
    for (long t = 1; t <= tenants; t++) {
      Map<String, ConfigCandidate> entries = new LinkedHashMap<>();
      for (int i = 0; i < Math.min(100, remaining); i++) {
        String ref = large ? String.format("%03d", i) + "丙".repeat(125) : "r" + i;
        entries.put(ref, candidate(t, ref, large));
      }
      remaining -= entries.size();
      Set<String> tombstones = extraTombstone && t == tenants ? Set.of("gone") : Set.of();
      var binding = new ConfigBinding(1, t, true, "rev", "0".repeat(64), entries, tombstones);
      result.put(t, new Scope("scope", Map.of(), new Present(binding)));
    }
    assertEquals(0, remaining); return result;
  }
  private static PartialCandidate emptyPartial(long tenant, String ref) {
    return new PartialCandidate(tenant, ref, OptionalLong.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
        OptionalInt.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
        Optional.empty(), Optional.empty(), Optional.empty());
  }
  private static Map<Long, Scope> invalidScopes(int count) {
    Map<Long, Scope> result = new LinkedHashMap<>(); int remaining = count;
    for (long tenant = 1; tenant <= 32; tenant++) {
      Map<String, PartialCandidate> partials = new LinkedHashMap<>();
      for (int i = 0; i < Math.min(100, remaining); i++) {
        String ref = "r" + i; partials.put(ref, emptyPartial(tenant, ref));
      }
      remaining -= partials.size();
      result.put(tenant, new Scope("scope", Map.of(), new Invalid(InvalidCode.STRUCTURE_INVALID, partials)));
    }
    assertEquals(0, remaining); return result;
  }
  @Test void realRootNodeLimitCountsEveryCandidateAndEmptyOptional() {
    // 17 root/lease/maps/payload + 30*12 tenant/scope/Present + 2919*17 candidate nodes.
    assertEquals(30, root(presentScopes(30, 2919, false, false), 0).tenants().size());
    assertThrows(OwnerContractException.class, () -> root(presentScopes(30, 2919, false, true), 0)); // 50001
    // Invalid: 17 root + 32*7 tenant/scope/fact/code/map + 2927*(key+container+15 fields).
    assertEquals(32, root(invalidScopes(2927), 0).tenants().size());
    assertThrows(OwnerContractException.class, () -> root(invalidScopes(2928), 0));
  }
  private static int text(String value) { return 5 + value.getBytes(StandardCharsets.UTF_8).length; }
  private static int candidateBytes(ConfigCandidate c) {
    return 5 + 9 + 9 + text(c.targetRef()) + text(c.channel()) + text(c.canonicalEndpoint())
        + text(c.canonicalHost()) + 5 + text(c.authMode()) + text(c.authProtocol()) + text(c.secretRef())
        + text(c.secretVersion()) + text(c.ownershipProofRef()) + text(c.ownershipProofVersion())
        + text(c.networkPolicyRef()) + text(c.networkPolicyVersion());
  }
  private static int expectedBytes(Map<Long, Scope> scopes) {
    int bytes = 5 + 2 + text("source") + text("epoch") + 9 + text("d1") + 1;
    bytes += 5 + text("lease") + text("instance") + text("boot") + text("trusted") + 13 + 13;
    bytes += 5 + 5 + 5; // payload length, tenant map, network table map
    for (Scope scope : scopes.values()) {
      var b = ((Present) scope.configFact()).binding();
      bytes += 9 + 5 + text(scope.scopeId()) + 5; // key, scope, scopeId, empty facts
      bytes += 5 + 5 + 9 + 2 + text(b.revision()) + text(b.fingerprint()) + 5 + 5;
      for (var e : b.candidates().entrySet()) bytes += text(e.getKey()) + candidateBytes(e.getValue());
      for (var ref : b.tombstones()) bytes += text(ref);
    }
    return bytes;
  }
  @Test void realRootByteLimitIncludesUtf8RepeatedKeysAndSinglePayload() {
    var scopes = presentScopes(12, 1200, true, false);
    int padding = 4 * 1024 * 1024 - expectedBytes(scopes);
    assertTrue(padding > 0 && padding < 1_048_576, "fixture must reach boundary with one bounded payload");
    assertEquals(12, root(scopes, padding).tenants().size());
    assertThrows(OwnerContractException.class, () -> root(scopes, padding + 1));
  }
}
