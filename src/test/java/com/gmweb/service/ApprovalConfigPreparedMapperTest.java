package com.gmweb.service;

import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigBinding;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigCandidate;
import com.gmweb.service.UnverifiedApprovalTarget.Candidate;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Pure value fixtures: construction supplies no source identity or publication authentication. */
class ApprovalConfigPreparedMapperTest {
  private static final String HASH = "a".repeat(64);

  private static ConfigCandidate configCandidate(int id) {
    String host = "host" + id + ".example.invalid";
    return new ConfigCandidate(42, id, "ref-" + id, "PRIVATE_WEBHOOK",
        "https://" + host + ":8443/hook/path?mode=full&x=1", host, 8443,
        "BEARER", "BEARER_V1", "secret-" + id, "s1", "proof-" + id, "p1", "policy-" + id, "n1");
  }

  private static Candidate candidate(int id) {
    return ApprovalConfigPreparedMapper.toCandidate(configCandidate(id));
  }

  private static PreparedApprovalTargetConfig checked(Map<String, Candidate> candidates, Set<String> tombstones) {
    return PreparedApprovalTargetConfig.structurallyChecked(1, 42, false, "revision", HASH, candidates, tombstones);
  }

  @Test void mapsEveryFieldAndTheCompleteDisabledBindingWithoutRewriting() {
    ConfigCandidate input = configCandidate(1);
    Candidate actual = ApprovalConfigPreparedMapper.toCandidate(input);
    assertAll(
        () -> assertEquals(input.tenantId(), actual.tenantId()),
        () -> assertEquals(input.userId(), actual.userId()),
        () -> assertEquals(input.targetRef(), actual.targetRef()),
        () -> assertEquals(input.channel(), actual.channel()),
        () -> assertEquals(input.canonicalEndpoint(), actual.canonicalEndpoint()),
        () -> assertEquals(input.canonicalHost(), actual.canonicalHost()),
        () -> assertEquals(input.port(), actual.port()),
        () -> assertEquals(input.authMode(), actual.authMode()),
        () -> assertEquals(input.authProtocol(), actual.authProtocol()),
        () -> assertEquals(input.secretRef(), actual.secretRef()),
        () -> assertEquals(input.secretVersion(), actual.secretVersion()),
        () -> assertEquals(input.ownershipProofRef(), actual.ownershipProofRef()),
        () -> assertEquals(input.ownershipProofVersion(), actual.ownershipProofVersion()),
        () -> assertEquals(input.networkPolicyRef(), actual.networkPolicyRef()),
        () -> assertEquals(input.networkPolicyVersion(), actual.networkPolicyVersion()));
    assertEquals("https://host1.example.invalid:8443/hook/path?mode=full&x=1", actual.canonicalEndpoint());
    assertEquals(8443, actual.port());

    Map<String, ConfigCandidate> source = new LinkedHashMap<>();
    source.put(input.targetRef(), input);
    source.put("ref-2", configCandidate(2));
    Set<String> removed = new LinkedHashSet<>(Set.of("deleted-1", "deleted-2"));
    var binding = new ConfigBinding(1, 42, false, "revision", HASH, source, removed);
    var prepared = ApprovalConfigPreparedMapper.toPrepared(binding);
    source.clear(); removed.clear();
    assertEquals(1, prepared.schemaVersion());
    assertEquals(42, prepared.tenantId());
    assertFalse(prepared.enabled());
    assertEquals("revision", prepared.revision());
    assertEquals(HASH, prepared.fingerprint()); // Deliberate fixed input, not a content authentication.
    assertEquals(Set.of("ref-1", "ref-2"), prepared.candidates().keySet());
    assertEquals(actual, prepared.candidates().get("ref-1"));
    assertEquals(candidate(2), prepared.candidates().get("ref-2"));
    assertEquals(Set.of("deleted-1", "deleted-2"), prepared.tombstones());
    assertThrows(UnsupportedOperationException.class, () -> prepared.candidates().clear());
    assertThrows(UnsupportedOperationException.class, () -> prepared.tombstones().clear());

    var empty = ApprovalConfigPreparedMapper.toPrepared(
        new ConfigBinding(1, 42, false, "revision", HASH, Map.of(), Set.of()));
    assertFalse(empty.enabled());
    assertTrue(empty.candidates().isEmpty());
    assertTrue(empty.tombstones().isEmpty());
  }

  @Test void freezesInputsAndIncludesTombstonesInValueEquality() {
    Map<String, Candidate> source = new HashMap<>(Map.of("ref-1", candidate(1)));
    Set<String> removed = new HashSet<>(Set.of("deleted"));
    var value = checked(source, removed);
    var equal = checked(Map.of("ref-1", candidate(1)), Set.of("deleted"));
    var otherTombstones = checked(Map.of("ref-1", candidate(1)), Set.of("another-deletion"));
    source.clear(); removed.clear();
    assertEquals(Set.of("ref-1"), value.candidates().keySet());
    assertEquals(Set.of("deleted"), value.tombstones());
    assertThrows(UnsupportedOperationException.class, () -> value.candidates().clear());
    assertThrows(UnsupportedOperationException.class, () -> value.tombstones().clear());
    assertEquals(value, equal);
    assertEquals(value.hashCode(), equal.hashCode());
    assertNotEquals(value, otherTombstones);
    var six = PreparedApprovalTargetConfig.structurallyChecked(1, 42, false, "revision", HASH,
        Map.of("ref-1", candidate(1)));
    var seven = checked(Map.of("ref-1", candidate(1)), Set.of());
    assertEquals(six, seven);
    assertEquals(six.hashCode(), seven.hashCode());
    assertEquals("PreparedApprovalTargetConfig", value.toString());
  }

  @Test void rejectsOverBudgetBeforeIterationAndChecksAgainDuringCopy() {
    Map<String, Candidate> sixty = new LinkedHashMap<>();
    Map<String, ConfigCandidate> configSixty = new LinkedHashMap<>();
    Set<String> forty = new LinkedHashSet<>();
    for (int i = 1; i <= 60; i++) {
      configSixty.put("ref-" + i, configCandidate(i));
      sixty.put("ref-" + i, candidate(i));
    }
    for (int i = 1; i <= 40; i++) forty.add("deleted-" + i);
    var limit = checked(sixty, forty);
    assertEquals(60, limit.candidates().size());
    assertEquals(40, limit.tombstones().size());
    assertEquals(limit, ApprovalConfigPreparedMapper.toPrepared(
        new ConfigBinding(1, 42, false, "revision", HASH, configSixty, forty)));
    forty.add("deleted-41");
    assertThrows(PreparedApprovalValuesException.class, () -> checked(sixty, forty));

    Map<String, Candidate> oversizedMap = new AbstractMap<>() {
      @Override public int size() { return 101; }
      @Override public Set<Entry<String, Candidate>> entrySet() { throw new AssertionError("must not iterate"); }
    };
    Set<String> oversizedSet = new AbstractSet<>() {
      @Override public int size() { return 101; }
      @Override public Iterator<String> iterator() { throw new AssertionError("must not iterate"); }
    };
    assertThrows(PreparedApprovalValuesException.class, () -> checked(oversizedMap, Set.of()));
    assertThrows(PreparedApprovalValuesException.class, () -> checked(Map.of(), oversizedSet));

    Set<String> misleadingSet = new AbstractSet<>() {
      @Override public int size() { return 1; }
      @Override public Iterator<String> iterator() { return forty.iterator(); }
    };
    assertThrows(PreparedApprovalValuesException.class, () -> checked(sixty, misleadingSet));
    Map<String, Candidate> many = new LinkedHashMap<>();
    for (int i = 1; i <= 101; i++) many.put("ref-" + i, candidate(i));
    Map<String, Candidate> misleadingMap = new AbstractMap<>() {
      @Override public int size() { return 1; }
      @Override public Set<Entry<String, Candidate>> entrySet() { return many.entrySet(); }
    };
    assertThrows(PreparedApprovalValuesException.class, () -> checked(misleadingMap, Set.of()));
  }

  @Test void rejectsInvalidAssociationsNullsAndUnsafeFailures() {
    Candidate first = candidate(1);
    Map<String, Candidate> valid = Map.of(first.targetRef(), first);
    assertThrows(PreparedApprovalValuesException.class, () -> checked(valid, Set.of(first.targetRef())));
    assertThrows(PreparedApprovalValuesException.class, () -> checked(Map.of("wrong-key", first), Set.of()));
    var wrongTenant = new Candidate(43, first.userId(), first.targetRef(), first.channel(),
        first.canonicalEndpoint(), first.canonicalHost(), first.port(), first.authMode(), first.authProtocol(),
        first.secretRef(), first.secretVersion(), first.ownershipProofRef(), first.ownershipProofVersion(),
        first.networkPolicyRef(), first.networkPolicyVersion());
    assertThrows(PreparedApprovalValuesException.class, () -> checked(Map.of("ref-1", wrongTenant), Set.of()));
    var badEndpoint = new Candidate(42, 1, "ref-1", first.channel(), first.canonicalEndpoint(),
        "wrong.example.invalid", first.port(), first.authMode(), first.authProtocol(), first.secretRef(),
        first.secretVersion(), first.ownershipProofRef(), first.ownershipProofVersion(),
        first.networkPolicyRef(), first.networkPolicyVersion());
    assertThrows(PreparedApprovalValuesException.class, () -> checked(Map.of("ref-1", badEndpoint), Set.of()));
    var conflict = new Candidate(42, 2, "ref-2", first.channel(), first.canonicalEndpoint(),
        first.canonicalHost(), first.port(), first.authMode(), first.authProtocol(), first.secretRef(),
        first.secretVersion(), first.ownershipProofRef(), first.ownershipProofVersion(),
        first.networkPolicyRef(), first.networkPolicyVersion());
    assertThrows(PreparedApprovalValuesException.class,
        () -> checked(Map.of("ref-1", first, "ref-2", conflict), Set.of()));
    assertThrows(PreparedApprovalValuesException.class, () -> checked(null, Set.of()));
    assertThrows(PreparedApprovalValuesException.class, () -> checked(valid, null));
    Map<String, Candidate> nullValue = new HashMap<>(); nullValue.put("ref-1", null);
    assertThrows(PreparedApprovalValuesException.class, () -> checked(nullValue, Set.of()));
    Map<String, Candidate> nullKey = new HashMap<>(); nullKey.put(null, first);
    assertThrows(PreparedApprovalValuesException.class, () -> checked(nullKey, Set.of()));
    Set<String> nullRef = new HashSet<>(); nullRef.add(null);
    assertThrows(PreparedApprovalValuesException.class, () -> checked(valid, nullRef));
    assertThrows(PreparedApprovalValuesException.class, () -> checked(valid, Set.of("bad ref")));
    assertThrows(PreparedApprovalValuesException.class, () -> checked(valid, Set.of("r".repeat(129))));
    var badRef = new Candidate(42, 1, "bad ref", first.channel(), first.canonicalEndpoint(), first.canonicalHost(),
        first.port(), first.authMode(), first.authProtocol(), first.secretRef(), first.secretVersion(),
        first.ownershipProofRef(), first.ownershipProofVersion(), first.networkPolicyRef(), first.networkPolicyVersion());
    assertThrows(PreparedApprovalValuesException.class, () -> checked(Map.of("bad ref", badRef), Set.of()));
    assertThrows(PreparedApprovalValuesException.class,
        () -> PreparedApprovalTargetConfig.structurallyChecked(2, 42, true, "revision", HASH, valid, Set.of()));
    assertThrows(PreparedApprovalValuesException.class,
        () -> PreparedApprovalTargetConfig.structurallyChecked(1, 42, true, "revision", "bad", valid, Set.of()));
    assertThrows(PreparedApprovalValuesException.class, () -> ApprovalConfigPreparedMapper.toCandidate(null));
    assertThrows(PreparedApprovalValuesException.class, () -> ApprovalConfigPreparedMapper.toPrepared(null));
    Set<String> failingSet = new AbstractSet<>() {
      @Override public int size() { return 1; }
      @Override public Iterator<String> iterator() { throw new IllegalArgumentException("sensitive-marker"); }
    };
    var failure = assertThrows(PreparedApprovalValuesException.class, () -> checked(valid, failingSet));
    assertEquals("PREPARED_VALUES_INVALID", failure.getMessage());
    assertEquals("PreparedApprovalValuesException", failure.toString());
    assertNull(failure.getCause());
    assertEquals(0, failure.getStackTrace().length);
    assertEquals(0, failure.getSuppressed().length);
  }
}
