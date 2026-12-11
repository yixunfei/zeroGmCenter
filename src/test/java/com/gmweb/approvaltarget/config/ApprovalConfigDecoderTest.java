package com.gmweb.approvaltarget.config;

import static com.gmweb.approvaltarget.config.ApprovalConfigValues.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.parser.ParserImpl;
import org.yaml.snakeyaml.reader.StreamReader;

class ApprovalConfigDecoderTest {
  record Slot(long id, String scope, int domain, int state, List<String> deleted) {}
  static Slot present(long id, String... deleted) { return new Slot(id, "scope-" + id, 1, 1, List.of(deleted)); }
  static Slot absent(long id) { return new Slot(id, "scope-" + id, 1, 0, List.of()); }
  static byte[] payload(String yaml, Slot... slots) { return payload(yaml, List.of(slots)); }
  static byte[] payload(String yaml, List<Slot> slots) {
    try {
      var bytes = new ByteArrayOutputStream(); var out = new DataOutputStream(bytes);
      out.writeBytes("GMC1"); out.writeInt(slots.size());
      for (var s : slots) {
        out.writeLong(s.id()); write(out, s.scope()); out.writeByte(s.domain()); out.writeByte(s.state());
        out.writeInt(s.deleted().size()); for (String ref : s.deleted()) write(out, ref);
      }
      write(out, yaml); out.flush(); return bytes.toByteArray();
    } catch (java.io.IOException impossible) { throw new AssertionError(impossible); }
  }
  static void write(DataOutputStream out, String value) throws java.io.IOException {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8); out.writeInt(bytes.length); out.write(bytes);
  }
  static String target(long tenant, long user, String ref, String host) {
    return "      '" + ref + "':\n        tenantId: " + tenant + "\n        userId: " + user
        + "\n        targetRef: '" + ref + "'\n        channel: PRIVATE_WEBHOOK\n        endpoint: 'https://" + host
        + "/hook'\n        allowedHost: '" + host + "'\n        secretRef: 'secret-a'\n        secretVersion: 's1'\n"
        + "        authMode: BEARER\n        authProtocol: BEARER_V1\n        ownershipProofRef: 'proof-a'\n"
        + "        ownershipProofVersion: 'p1'\n        networkPolicyRef: 'network-a'\n        networkPolicyVersion: 'n1'\n";
  }
  static String tenant(long id, boolean enabled, String targets) {
    return "  '" + id + "':\n    enabled: " + enabled + "\n    revision: 'rev-1'\n    targets:"
        + (targets.isEmpty() ? " {}\n" : "\n" + targets);
  }
  static String doc(String tenants) { return "schemaVersion: 1\ntenants:" + (tenants.isEmpty() ? " {}\n" : "\n" + tenants); }
  static String one() { return doc(tenant(42, true, target(42, 7, "target-a", "notify.example.invalid"))); }
  static TenantFact fact(byte[] data, long id) { return ApprovalConfigDecoder.decode(data).tenants().get(id).fact(); }
  static ConfigUnavailableException unavailable(byte[] data) {
    var ex = assertThrows(ConfigUnavailableException.class, () -> ApprovalConfigDecoder.decode(data));
    assertEquals("CONFIG_UNAVAILABLE", ex.code()); assertEquals("CONFIG_UNAVAILABLE", ex.getMessage());
    assertNull(ex.getCause()); assertEquals(0, ex.getSuppressed().length); assertEquals(0, ex.getStackTrace().length);
    assertEquals("ConfigUnavailableException", ex.toString()); return ex;
  }
  @Test void enabledDisabledAbsentEmptyAndCompleteCandidate() {
    var projection = ApprovalConfigDecoder.decode(payload(one(), present(42, "deleted"), absent(43)));
    var present = (Present) projection.tenants().get(42L).fact();
    assertEquals(ApprovalConfigValuesTest.candidate(), present.binding().candidates().get("target-a"));
    assertEquals("0dc58449c71ddaefa4d70c08271caf797679a27f6e318bc511f7172170eab705", present.binding().fingerprint());
    assertEquals(1, present.binding().schemaVersion()); assertTrue(present.binding().enabled());
    assertEquals("rev-1", present.binding().revision()); assertEquals(Set.of("deleted"), present.binding().tombstones());
    assertInstanceOf(Absent.class, projection.tenants().get(43L).fact());
    assertEquals(RefDomain.ALL_LEGAL_ROUTE_REFS_V1, projection.tenants().get(42L).refDomain());
    var closed = (Present) fact(payload(doc(tenant(42, false, "")), present(42)), 42);
    assertFalse(closed.binding().enabled()); assertTrue(closed.binding().candidates().isEmpty());
    assertTrue(closed.binding().tombstones().isEmpty());
    assertInstanceOf(Absent.class, fact(payload(doc(""), absent(1)), 1));
    byte[] bytes = payload(one(), present(42)); var saved = ApprovalConfigDecoder.decode(bytes);
    Arrays.fill(bytes, (byte)0); assertEquals(ApprovalConfigValuesTest.candidate(),
        ((Present)saved.tenants().get(42L).fact()).binding().candidates().get("target-a"));
  }
  @Test void rejectsManifestBodyDisagreementInvalidVersionsOrderLengthsAndTruncation() {
    unavailable(payload(one(), absent(42))); unavailable(payload(one(), present(43)));
    unavailable(payload(doc(""), present(42))); unavailable(payload(one(), present(42, "target-a")));
    unavailable(payload(one(), new Slot(42, "scope", 2, 1, List.of())));
    unavailable(payload(one(), new Slot(42, "scope", 1, 2, List.of())));
    unavailable(payload(doc(""), new Slot(1, "scope", 1, 0, List.of("x"))));
    unavailable(payload(one(), present(42, "z", "a"))); unavailable(payload(one(), present(42, "x", "x")));
    unavailable(payload(doc(""), absent(2), absent(1))); unavailable(payload(doc(""), absent(1), absent(1)));
    unavailable(payload(doc(""), new Slot(1, "e\u0301", 1, 0, List.of())));
    byte[] original = payload(one(), present(42));
    byte[] version = original.clone(); version[3] = '2'; unavailable(version);
    byte[] huge = original.clone(); ByteBuffer.wrap(huge).putInt(16, -1); unavailable(huge);
    byte[] hugeCount = original.clone(); ByteBuffer.wrap(hugeCount).putInt(4, -1); unavailable(hugeCount);
    byte[] trailing = Arrays.copyOf(original, original.length + 1); unavailable(trailing);
    for (int i = 0; i < original.length; i++) unavailable(Arrays.copyOf(original, i));
    byte[] invalidUtf8 = original.clone(); invalidUtf8[20] = (byte)0xff; unavailable(invalidUtf8);
  }
  @Test void attributedInvalidPartialAndUnprovableAbsence() {
    String invalid = one().replace("        ownershipProofVersion: 'p1'\n", "");
    var result = (Invalid) fact(payload(invalid, present(42), absent(43)), 42);
    assertEquals(InvalidCode.STRUCTURE_INVALID, result.code());
    var p = result.partials().get("target-a");
    assertEquals(42, p.tenantId()); assertEquals(7, p.userId().orElseThrow());
    assertTrue(p.ownershipProofVersion().isEmpty()); assertEquals("secret-a", p.secretRef().orElseThrow());
    assertEquals("notify.example.invalid", p.canonicalHost().orElseThrow()); assertEquals(443, p.port().orElseThrow());
    assertInstanceOf(Absent.class, fact(payload(invalid, present(42), absent(43)), 43));
    var badId = (Invalid) fact(payload(one().replace("tenantId: 42", "tenantId: 43"), present(42)), 42);
    assertTrue(badId.partials().isEmpty());
    String duplicated = one().replace("targetRef: 'target-a'", "targetRef: 'target-a'\n        targetRef: 'target-a'");
    assertTrue(((Invalid)fact(payload(duplicated, present(42)), 42)).partials().isEmpty());
    unavailable(payload(invalid + "  'broken': {}\n", present(42), absent(43)));
    unavailable(payload("schemaVersion: 1\ntenants: [", absent(43)));
    unavailable(payload(one().replace("'42':", "'unknown':"), absent(43)));
  }
  @Test void crossTenantConflictIncludesOtherwiseInvalidRecords() {
    String a = tenant(42, true, target(42, 7, "a", "same.example.invalid"));
    String b = tenant(43, true, target(43, 8, "b", "same.example.invalid"));
    String input = doc(a.replace("authMode: BEARER", "authMode: WRONG") + b);
    var projection = ApprovalConfigDecoder.decode(payload(input, present(42), present(43)));
    assertEquals(InvalidCode.CONFLICT, ((Invalid)projection.tenants().get(42L).fact()).code());
    assertEquals(InvalidCode.CONFLICT, ((Invalid)projection.tenants().get(43L).fact()).code());
    unavailable(payload(input.replace("userId: 7", "userId: 'unknown'"), present(42), present(43)));
  }
  @Test void sameTenantConflictKeepsOnlyIndependentCompletePartialWithControls() {
    String a = target(42, 7, "a", "shared.example.invalid");
    String b = target(42, 8, "b", "shared.example.invalid");
    String safe = target(42, 9, "safe", "safe.example.invalid");
    var conflict = (Invalid) fact(payload(doc(tenant(42, true, a + b + safe)), present(42)), 42);
    assertEquals(InvalidCode.CONFLICT, conflict.code());
    assertEquals(Set.of("safe"), conflict.partials().keySet());
    assertCompletePartial(conflict.partials().get("safe"), 42, 9, "safe", "safe.example.invalid");

    String independent = a + b.replace("shared.example.invalid", "second.example.invalid") + safe;
    var valid = (Present) fact(payload(doc(tenant(42, true, independent)), present(42)), 42);
    assertEquals(Set.of("a", "b", "safe"), valid.binding().candidates().keySet());
    var malformed = (Invalid) fact(payload(doc(tenant(42, true,
        independent.replaceFirst("authMode: BEARER", "authMode: WRONG"))), present(42)), 42);
    assertEquals(InvalidCode.STRUCTURE_INVALID, malformed.code());
    assertCompletePartial(malformed.partials().get("safe"), 42, 9, "safe", "safe.example.invalid");
  }
  @Test void crossTenantEndpointAndRefConflictsKeepIndependentPartials() {
    String aSafe = target(42, 9, "safe-a", "safe-a.example.invalid");
    String bSafe = target(43, 10, "safe-b", "safe-b.example.invalid");
    for (boolean sameRef : List.of(false, true)) {
      String a = target(42, 7, "a", "shared.example.invalid");
      String b = sameRef ? target(43, 8, "a", "different.example.invalid")
          : target(43, 8, "b", "shared.example.invalid");
      var decoded = ApprovalConfigDecoder.decode(payload(doc(tenant(42, true, a + aSafe)
          + tenant(43, true, b + bSafe)), present(42), present(43)));
      var left = (Invalid) decoded.tenants().get(42L).fact();
      var right = (Invalid) decoded.tenants().get(43L).fact();
      assertEquals(InvalidCode.CONFLICT, left.code()); assertEquals(InvalidCode.CONFLICT, right.code());
      assertEquals(Set.of("safe-a"), left.partials().keySet());
      assertEquals(Set.of("safe-b"), right.partials().keySet());
      assertCompletePartial(left.partials().get("safe-a"), 42, 9, "safe-a", "safe-a.example.invalid");
      assertCompletePartial(right.partials().get("safe-b"), 43, 10, "safe-b", "safe-b.example.invalid");
    }
  }
  @Test void allConflictParticipantsAndDuplicateAssociationsAreExcluded() {
    String shared = "shared.example.invalid";
    String duplicate = target(42, 11, "duplicate", "duplicate.example.invalid");
    String targets = target(42, 7, "a", shared) + target(42, 7, "before", shared)
        + target(42, 8, "b", shared) + target(42, 7, "after", shared) + duplicate + duplicate
        + target(42, 9, "safe", "safe.example.invalid");
    var result = (Invalid) fact(payload(doc(tenant(42, true, targets)), present(42)), 42);
    assertEquals(InvalidCode.CONFLICT, result.code());
    assertEquals(Set.of("safe"), result.partials().keySet());
    assertCompletePartial(result.partials().get("safe"), 42, 9, "safe", "safe.example.invalid");

    String unassociated = target(42, 12, "unknown", "unknown.example.invalid")
        .replace("targetRef: 'unknown'", "targetRef: 'unknown'\n        targetRef: 'unknown'");
    var ambiguous = (Invalid) fact(payload(doc(tenant(42, true, targets + unassociated)), present(42)), 42);
    assertEquals(InvalidCode.CONFLICT, ambiguous.code()); assertTrue(ambiguous.partials().isEmpty());
  }
  @Test void uncertainIdentityOrRepeatedEndpointCannotExposePotentialConflict() {
    String conflict = target(42, 7, "a", "shared.example.invalid")
        + target(42, 8, "b", "shared.example.invalid");
    String safe = target(42, 9, "safe", "safe.example.invalid");
    String survivor = target(42, 10, "survivor", "survivor.example.invalid");
    String unknownUser = target(42, 11, "uncertain", "safe.example.invalid")
        .replace("userId: 11", "userId: 'unknown'");
    String duplicateEndpoint = target(42, 11, "uncertain", "other.example.invalid")
        .replace("endpoint: 'https://other.example.invalid/hook'",
            "endpoint: 'https://other.example.invalid/hook'\n        endpoint: 'https://safe.example.invalid/hook'");
    for (String uncertain : List.of(unknownUser, duplicateEndpoint)) {
      String input = doc(tenant(42, true, conflict + uncertain + safe + survivor));
      var result = (Invalid) fact(payload(input, present(42)), 42);
      assertEquals(InvalidCode.CONFLICT, result.code());
      assertEquals(Set.of("survivor"), result.partials().keySet());
      assertCompletePartial(result.partials().get("survivor"), 42, 10, "survivor", "survivor.example.invalid");
      unavailable(payload(doc(tenant(42, true, conflict + uncertain + safe + survivor)
          + tenant(43, true, target(43, 12, "other", "other-tenant.example.invalid"))), present(42), present(43)));
    }
  }
  static void assertCompletePartial(PartialCandidate actual, long tenant, long user, String ref, String host) {
    assertEquals(new PartialCandidate(tenant, ref, OptionalLong.of(user), Optional.of("PRIVATE_WEBHOOK"),
        Optional.of("https://" + host + "/hook"), Optional.of(host), OptionalInt.of(443), Optional.of("BEARER"),
        Optional.of("BEARER_V1"), Optional.of("secret-a"), Optional.of("s1"), Optional.of("proof-a"),
        Optional.of("p1"), Optional.of("network-a"), Optional.of("n1")), actual);
  }
  @Test void candidateTombstoneTenantAndInputBudgetsAreSimultaneous() {
    var list = new StringBuilder();
    for (int i = 0; i < 100; i++) list.append(target(42, 7, "t" + i, "same.example.invalid"));
    String hundred = doc(tenant(42, true, list.toString()));
    assertEquals(100, ((Present)fact(payload(hundred, present(42)), 42)).binding().candidates().size());
    unavailable(payload(hundred, present(42, "removed")));
    list.append(target(42, 7, "t100", "same.example.invalid"));
    unavailable(payload(doc(tenant(42, true, list.toString())), present(42)));
    List<Slot> slots = new ArrayList<>(); for (int i = 1; i <= 64; i++) slots.add(absent(i));
    assertEquals(64, ApprovalConfigDecoder.decode(payload(doc(""), slots)).tenants().size());
    slots.add(absent(65)); unavailable(payload(doc(""), slots));
    byte[] base = payload(one(), present(42));
    String padding = "#" + "x".repeat(ApprovalConfigYaml.MAX_BYTES - base.length - 1);
    byte[] exact = payload(one() + padding, present(42)); assertEquals(ApprovalConfigYaml.MAX_BYTES, exact.length);
    assertInstanceOf(Present.class, fact(exact, 42)); unavailable(payload(one() + padding + "x", present(42)));
  }
  @Test void yamlDepthScalarAndEventBudgetsDistinguishStructureFromBudget() {
    String prefix = doc(tenant(42, true, ""));
    String depth8 = prefix + "    extra: " + "[".repeat(5) + "x" + "]".repeat(5) + "\n";
    assertInstanceOf(Invalid.class, fact(payload(depth8, present(42)), 42));
    unavailable(payload(prefix + "    extra: " + "[".repeat(6) + "x" + "]".repeat(6) + "\n", present(42)));
    assertInstanceOf(Invalid.class, fact(payload(prefix + "    extra: " + "x".repeat(512) + "\n", present(42)), 42));
    unavailable(payload(prefix + "    extra: " + "x".repeat(513) + "\n", present(42)));
    String start = prefix + "    extra: [", end = "]\n";
    int overhead = events(start + end); int n = ApprovalConfigYaml.MAX_EVENTS - overhead;
    String max = start + "x,".repeat(n - 1) + "x" + end;
    assertEquals(ApprovalConfigYaml.MAX_EVENTS, events(max));
    assertInstanceOf(Invalid.class, fact(payload(max, present(42)), 42));
    unavailable(payload(start + "x,".repeat(n) + "x" + end, present(42)));
  }
  static int events(String yaml) {
    var parser = new ParserImpl(new StreamReader(new StringReader(yaml)), new LoaderOptions());
    int count = 0; while (parser.getEvent() != null) count++; return count;
  }
}
