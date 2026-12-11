package com.gmweb.service;

import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigBinding;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigCandidate;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.*;
import com.gmweb.service.LegacyApprovalEvent.*;
import com.gmweb.service.LegacyApprovalRecipientReader.RoutePreparation;
import com.gmweb.service.LegacyApprovalRecipients.Group;
import com.gmweb.service.LegacyApprovalRecipients.Reference;
import com.gmweb.service.PreparedApprovalEvent.ScopedOwnerSource;
import com.gmweb.service.PreparedApprovalEvent.TargetInput;
import com.gmweb.service.UnauthorisedApprovalRoute.Binding;
import com.gmweb.service.UnauthorisedApprovalRoute.Snapshot;
import com.gmweb.service.UnverifiedApprovalTarget.Candidate;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** Fake data exercises shape only; it is not a trusted identity, owner, or publication. */
class PreparedApprovalValuesTest {
  private static final String HASH = "a".repeat(64);
  private static final String MARK = "sensitive-marker";

  private record Facts(Reference ref, String incarnation, Candidate candidate,
      OwnershipBinding ownership, NetworkBinding network, SecretBinding secret) {
    TargetInput input() { return TargetInput.of(ref, incarnation, candidate, ownership, network, secret); }
    Facts withRef(Reference value) { return new Facts(value, incarnation, candidate, ownership, network, secret); }
    Facts withIncarnation(String value) { return new Facts(ref, value, candidate, ownership, network, secret); }
    Facts withCandidate(Candidate value) { return new Facts(ref, incarnation, value, ownership, network, secret); }
    Facts withOwnership(OwnershipBinding value) { return new Facts(ref, incarnation, candidate, value, network, secret); }
    Facts withNetwork(NetworkBinding value) { return new Facts(ref, incarnation, candidate, ownership, value, secret); }
    Facts withSecret(SecretBinding value) { return new Facts(ref, incarnation, candidate, ownership, network, value); }
  }

  private static final class Fixture {
    final List<Binding> bindings = new ArrayList<>();
    final List<Reference> references = new ArrayList<>();
    final Map<String, Candidate> candidates = new LinkedHashMap<>();
    final List<ScopedOwnerSource> sources = new ArrayList<>();
    final List<Facts> facts = new ArrayList<>();
    final byte[] address = {10, 0, 0, 0}, digest = {1, 2, 3};
    final Set<Group> groups = EnumSet.of(Group.REQUESTER);

    Fixture(int count) {
      for (Kind kind : Kind.values()) sources.add(ScopedOwnerSource.structurallyChecked(42,
          PreparedApprovalOwnerSource.structurallyChecked(kind, MARK, "scope", "epoch", 1, "digest")));
      for (int i = 1; i <= count; i++) add(i);
    }
    void add(int i) {
      String ref = "ref-" + i, host = "host" + i + ".example.invalid";
      var binding = new Binding(42, i, ref, UnauthorisedApprovalRoute.Channel.PRIVATE_WEBHOOK);
      var reference = new Reference(42, i, binding, groups, Entry.ITEM);
      var candidate = new Candidate(42, i, ref, "PRIVATE_WEBHOOK", "https://" + host + "/hook?q=one",
          host, 443, "BEARER", "BEARER_V1", "secret-" + i, "s1", "proof-" + i, "p1", "policy-" + i, "n1");
      var ownership = new OwnershipBinding(new OwnershipRequest(42, i, ref, Channel.PRIVATE_WEBHOOK,
          candidate.canonicalEndpoint(), candidate.ownershipProofRef(), "p1"), "recipient-" + i,
          "recipient-inc-" + i, "scope-v1", 1, OwnershipState.ACTIVE);
      var network = new NetworkBinding(new NetworkRequest(42, host, 443, "policy-" + i, "n1"),
          List.of(new Cidr(address, 8)), "table", "table-v1", digest, NetworkState.APPROVED);
      var secret = new SecretBinding(42, "secret-" + i, "s1", "acl-v1", SecretState.ACTIVE,
          ExactVersionCapability.IMMUTABLE_EXACT);
      bindings.add(binding); references.add(reference); candidates.put(ref, candidate);
      facts.add(new Facts(reference, "business-inc-" + i, candidate, ownership, network, secret));
    }
    LegacyApprovalObservation observation() {
      return new LegacyApprovalObservation(42, 11, 12, 13L, KindEvent.pending(),
          LegacyApprovalHint.Outcome.SUBMITTED, LegacyApprovalObservation.Source.COMMITTED_HINT,
          Parent.SUBMITTED, Child.PENDING_APPROVAL, Approval.PENDING, Instant.parse("2026-11-04T00:00:00Z"),
          false, Entry.ITEM);
    }
    RoutePreparation route() throws Exception {
      var snapshot = new Snapshot(42, "route-v1", HASH, true, true,
          UnauthorisedApprovalRoute.Status.CANDIDATES, UnauthorisedApprovalRoute.Error.NONE, bindings);
      var recipients = new LegacyApprovalRecipients(LegacyApprovalRecipients.Status.ELIGIBLE, observation(),
          "route-v1", HASH, true, true, references);
      var constructor = RoutePreparation.class.getDeclaredConstructor(Snapshot.class, LegacyApprovalRecipients.class, List.class);
      constructor.setAccessible(true); // Test-only forged shapes; no authorized identity is manufactured.
      return constructor.newInstance(snapshot, recipients, List.of());
    }
    PreparedApprovalTargetConfig config() {
      return PreparedApprovalTargetConfig.structurallyChecked(1, 42, true, "config-v1", HASH, candidates);
    }
    PreparedApprovalEvent event() throws Exception {
      return PreparedApprovalEvent.structurallyChecked(route(), config(), sources,
          facts.stream().map(Facts::input).toList());
    }
    void replaceCandidate(Candidate candidate) {
      Facts old = facts.get(0);
      candidates.remove(old.candidate().targetRef());
      candidates.put(candidate.targetRef(), candidate);
      facts.set(0, old.withCandidate(candidate));
    }
    void replaceReference(Reference reference) {
      references.set(0, reference);
      facts.set(0, facts.get(0).withRef(reference));
    }
  }

  /* Avoid a collision between the owner Kind and event Kind imports. */
  private static final class KindEvent {
    static LegacyApprovalEvent.Kind pending() { return LegacyApprovalEvent.Kind.APPROVAL_PENDING; }
  }

  private static Candidate candidate(Candidate c, String field, String value) {
    return new Candidate(field.equals("tenant") ? Long.parseLong(value) : c.tenantId(),
        field.equals("user") ? Long.parseLong(value) : c.userId(),
        field.equals("ref") ? value : c.targetRef(), field.equals("channel") ? value : c.channel(),
        field.equals("endpoint") ? value : c.canonicalEndpoint(), c.canonicalHost(), c.port(), c.authMode(),
        c.authProtocol(), c.secretRef(), field.equals("secretVersion") ? value : c.secretVersion(),
        c.ownershipProofRef(), c.ownershipProofVersion(), c.networkPolicyRef(), c.networkPolicyVersion());
  }

  private static OwnershipBinding ownership(Facts f, String field) {
    var x = f.ownership(); var r = x.request();
    var request = new OwnershipRequest(field.equals("tenant") ? 43 : r.tenantId(),
        field.equals("user") ? r.userId() + 1 : r.userId(), field.equals("ref") ? "other" : r.targetRef(),
        field.equals("channel") ? Channel.PRIVATE_IM : r.channel(),
        field.equals("endpoint") ? "https://host1.example.invalid/other?q=two" : r.canonicalEndpoint(),
        field.equals("proof") ? "other" : r.proofRef(), field.equals("version") ? "other" : r.expectedVersion());
    return new OwnershipBinding(request, x.stableRecipientId(), x.identityIncarnation(), x.exclusiveScopeVersion(),
        x.revocationGeneration(), x.state());
  }
  private static NetworkBinding network(Facts f, String field) {
    var x = f.network(); var r = x.request();
    var request = new NetworkRequest(field.equals("tenant") ? 43 : r.tenantId(),
        field.equals("host") ? "other.example.invalid" : r.canonicalHost(), field.equals("port") ? 444 : r.port(),
        field.equals("ref") ? "other" : r.policyRef(), field.equals("version") ? "other" : r.expectedVersion());
    var cidrs = field.equals("empty") ? List.<Cidr>of()
        : field.equals("duplicate") ? List.of(x.approvedCidrs().get(0), x.approvedCidrs().get(0)) : x.approvedCidrs();
    return new NetworkBinding(request, cidrs, field.equals("tableRef") ? "other-table" : x.tableRef(),
        x.addressTableVersion(), x.addressTableDigest(), x.state());
  }
  private static SecretBinding secret(Facts f, String field) {
    var x = f.secret();
    return new SecretBinding(field.equals("tenant") ? 43 : x.tenantId(),
        field.equals("ref") ? "other" : x.secretRef(), field.equals("version") ? "other" : x.currentVersion(),
        x.aclVersion(), x.state(), x.exactVersionCapability());
  }

  @Test void fullValuesAcceptOneAndOneHundredAndRejectZeroOrOneHundredAndOne() throws Exception {
    var one = new Fixture(1);
    var event = one.event();
    assertEquals(1, event.targets().size());
    assertEquals(one.observation(), event.observation());
    assertEquals("/api/legacy-export-approvals/items/13", event.targets().get(0).relativeEntry());
    assertEquals(one.facts.get(0).candidate(), event.targets().get(0).candidate());
    var hundred = new Fixture(100);
    var full = hundred.event();
    assertEquals(100, full.targets().size());
    assertEquals(100, full.config().candidates().size());
    assertEquals(100, full.route().bindings().size());
    assertThrows(PreparedApprovalValuesException.class,
        () -> PreparedApprovalEvent.structurallyChecked(one.route(), one.config(), one.sources, List.of()));
    List<TargetInput> over = new ArrayList<>(hundred.facts.stream().map(Facts::input).toList());
    over.add(over.get(0));
    assertThrows(PreparedApprovalValuesException.class,
        () -> PreparedApprovalEvent.structurallyChecked(hundred.route(), hundred.config(), hundred.sources, over));
    hundred.add(101);
    assertThrows(PreparedApprovalValuesException.class, hundred::config);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ownership:tenant", "ownership:user", "ownership:ref", "ownership:channel",
      "ownership:endpoint", "ownership:proof", "ownership:version", "ownership:missing", "network:tenant", "network:host",
      "network:port", "network:ref", "network:version", "network:empty", "network:duplicate",
      "network:missing", "secret:tenant", "secret:ref", "secret:version", "secret:missing",
      "candidate:tenant", "candidate:user", "candidate:ref",
      "candidate:channel", "selectedCandidate", "selectedBinding", "incarnation:null", "incarnation:empty",
      "incarnation:long", "source:duplicate", "source:missing", "source:tenant",
      "target:duplicate", "target:missing"})
  void rejectsMismatchesWithoutReturningAnyPartialPlan(String test) throws Exception {
    var fixture = new Fixture(2);
    assertEquals(2, fixture.event().targets().size()); // Matched control for every mutation.
    Facts f = fixture.facts.get(1); // Keep target 1 valid to exercise whole-event failure.
    String[] parts = test.split(":");
    switch (parts[0]) {
      case "ownership" -> f = f.withOwnership(parts[1].equals("missing") ? null : ownership(f, parts[1]));
      case "network" -> f = f.withNetwork(parts[1].equals("missing") ? null : network(f, parts[1]));
      case "secret" -> f = f.withSecret(parts[1].equals("missing") ? null : secret(f, parts[1]));
      case "candidate" -> {
        String value = switch (parts[1]) {
          case "tenant" -> "43"; case "user" -> "99"; case "ref" -> "other"; default -> "PRIVATE_IM";
        };
        Candidate changed = candidate(f.candidate(), parts[1], value);
        fixture.candidates.remove(f.candidate().targetRef());
        fixture.candidates.put(changed.targetRef(), changed);
        f = f.withCandidate(changed);
      }
      case "selectedCandidate" -> f = f.withCandidate(candidate(f.candidate(), "endpoint",
          "https://host2.example.invalid/other?q=two"));
      case "selectedBinding" -> f = f.withRef(new Reference(42, 2,
          new Binding(42, 2, "other", UnauthorisedApprovalRoute.Channel.PRIVATE_WEBHOOK),
          Set.of(Group.REQUESTER), Entry.ITEM));
      case "incarnation" -> f = f.withIncarnation(switch (parts[1]) {
        case "null" -> null; case "empty" -> ""; default -> "x".repeat(257);
      });
      case "source" -> {
        if (parts[1].equals("duplicate")) fixture.sources.set(3, fixture.sources.get(0));
        else if (parts[1].equals("missing")) fixture.sources.remove(3);
        else fixture.sources.set(3, ScopedOwnerSource.structurallyChecked(43, fixture.sources.get(3).source()));
      }
      case "target" -> { if (parts[1].equals("duplicate")) f = fixture.facts.get(0); }
      default -> fail("unknown case");
    }
    fixture.facts.set(1, f);
    if (test.equals("target:missing")) fixture.facts.remove(1);
    var failure = assertThrows(PreparedApprovalValuesException.class, fixture::event);
    assertEquals("PREPARED_VALUES_INVALID", failure.getMessage());
    assertNull(failure.getCause());
  }

  @Test void privateImAndBothRecipientEntriesRemainValidWhenAllValuesMatch() throws Exception {
    var fixture = new Fixture(1);
    var prior = fixture.facts.get(0);
    var binding = new Binding(42, 1, "ref-1", UnauthorisedApprovalRoute.Channel.PRIVATE_IM);
    fixture.bindings.set(0, binding);
    fixture.replaceReference(new Reference(42, 1, binding, Set.of(Group.OPERATIONS), Entry.RUN_APPROVAL));
    fixture.replaceCandidate(candidate(prior.candidate(), "channel", "PRIVATE_IM"));
    Facts f = fixture.facts.get(0);
    var r = f.ownership().request();
    var ownership = new OwnershipBinding(new OwnershipRequest(42, 1, r.targetRef(), Channel.PRIVATE_IM,
        r.canonicalEndpoint(), r.proofRef(), r.expectedVersion()), f.ownership().stableRecipientId(),
        f.ownership().identityIncarnation(), f.ownership().exclusiveScopeVersion(), 1, OwnershipState.ACTIVE);
    fixture.facts.set(0, f.withOwnership(ownership));
    assertEquals("/api/scheduled-jobs/11/runs/12/export-approval",
        fixture.event().targets().get(0).relativeEntry());
  }

  @Test void fullFieldsAreComparedEvenWhenRevisionAndDigestAreUnchanged() throws Exception {
    var base = new Fixture(1);
    var first = base.event();
    var equal = new Fixture(1).event();
    assertEquals(first, equal);
    assertEquals(first.hashCode(), equal.hashCode());
    var differentTable = new Fixture(1);
    var facts = differentTable.facts.get(0);
    differentTable.facts.set(0, facts.withNetwork(network(facts, "tableRef")));
    assertNotEquals(first, differentTable.event());
    for (String endpoint : List.of("https://host1.example.invalid/other?q=one",
        "https://host1.example.invalid/hook?q=two")) {
      var changed = new Fixture(1);
      var c = candidate(changed.facts.get(0).candidate(), "endpoint", endpoint);
      changed.replaceCandidate(c);
      Facts f = changed.facts.get(0);
      var r = f.ownership().request();
      var o = new OwnershipBinding(new OwnershipRequest(r.tenantId(), r.userId(), r.targetRef(), r.channel(),
          endpoint, r.proofRef(), r.expectedVersion()), f.ownership().stableRecipientId(),
          f.ownership().identityIncarnation(), f.ownership().exclusiveScopeVersion(), 1, OwnershipState.ACTIVE);
      changed.facts.set(0, f.withOwnership(o));
      assertNotEquals(first.config(), changed.event().config());
      assertNotEquals(first, changed.event());
    }
    var entry = new Fixture(1);
    var old = entry.references.get(0);
    entry.replaceReference(new Reference(42, 1, old.binding(), old.groups(), Entry.RUN_APPROVAL));
    assertNotEquals(first, entry.event());
    var groups = new Fixture(1);
    old = groups.references.get(0);
    groups.replaceReference(new Reference(42, 1, old.binding(), Set.of(Group.REQUESTER, Group.APPROVER), Entry.ITEM));
    assertNotEquals(first, groups.event());
    var version = new Fixture(1);
    version.replaceCandidate(candidate(version.facts.get(0).candidate(), "secretVersion", "s2"));
    Facts f = version.facts.get(0);
    version.facts.set(0, f.withSecret(new SecretBinding(42, f.secret().secretRef(), "s2", "acl-v1",
        SecretState.ACTIVE, ExactVersionCapability.IMMUTABLE_EXACT)));
    assertNotEquals(first, version.event());
  }

  @Test void deepCopiesAreBoundedAndNoSensitiveDetailsEscape() throws Exception {
    var fixture = new Fixture(1);
    var event = fixture.event();
    var target = event.targets().get(0);
    var input = fixture.facts.get(0).input();
    fixture.address[0] = 99; fixture.digest[0] = 99; fixture.groups.clear();
    fixture.bindings.clear(); fixture.references.clear(); fixture.candidates.clear(); fixture.sources.clear();
    assertEquals(10, target.network().approvedCidrs().get(0).network()[0]);
    assertEquals(1, target.network().addressTableDigest()[0]);
    target.network().approvedCidrs().get(0).network()[0] = 77;
    target.network().addressTableDigest()[0] = 77;
    assertEquals(10, target.network().approvedCidrs().get(0).network()[0]);
    assertEquals(1, target.network().addressTableDigest()[0]);
    assertEquals(Set.of(Group.REQUESTER), target.reference().groups());
    assertThrows(UnsupportedOperationException.class, () -> event.targets().clear());
    assertThrows(UnsupportedOperationException.class, () -> event.route().bindings().clear());
    assertThrows(UnsupportedOperationException.class, () -> event.config().candidates().clear());
    assertThrows(UnsupportedOperationException.class, () -> event.sources().clear());
    assertThrows(UnsupportedOperationException.class, () -> target.reference().groups().clear());
    assertThrows(UnsupportedOperationException.class, () -> target.network().approvedCidrs().clear());
    var badMap = new AbstractMap<String, Candidate>() {
      @Override public Set<Entry<String, Candidate>> entrySet() { throw new IllegalArgumentException(MARK); }
      @Override public int size() { return 1; }
    };
    var failure = assertThrows(PreparedApprovalValuesException.class,
        () -> PreparedApprovalTargetConfig.structurallyChecked(1, 42, true, "v1", HASH, badMap));
    assertEquals("PREPARED_VALUES_INVALID", failure.getMessage());
    assertNull(failure.getCause());
    for (Object value : List.of(event, target, input, event.config(), event.sources().get(Kind.CONFIG),
        event.sources().get(Kind.CONFIG).source(), failure)) {
      assertFalse(value.toString().contains(MARK));
      assertFalse(value.toString().contains("example.invalid"));
    }
    for (Class<?> type : List.of(PreparedApprovalEvent.class, PreparedApprovalEvent.PreparedTarget.class,
        TargetInput.class, ScopedOwnerSource.class, PreparedApprovalTargetConfig.class, PreparedApprovalOwnerSource.class)) {
      for (Field field : type.getDeclaredFields()) {
        if (Modifier.isStatic(field.getModifiers())) continue;
        String name = field.getType().getName();
        assertFalse(Stream.of("Root", "Witness", "Read", "Connection").anyMatch(name::contains));
        assertFalse(field.getType().isArray());
        assertFalse(field.getName().toLowerCase().contains("plaintext"));
      }
    }
  }

  @Test void eventRetainsCompleteConfigAndComparesTombstones() throws Exception {
    var fixture = new Fixture(1);
    var c = fixture.candidates.get("ref-1");
    var source = new ConfigCandidate(c.tenantId(), c.userId(), c.targetRef(), c.channel(), c.canonicalEndpoint(),
        c.canonicalHost(), c.port(), c.authMode(), c.authProtocol(), c.secretRef(), c.secretVersion(),
        c.ownershipProofRef(), c.ownershipProofVersion(), c.networkPolicyRef(), c.networkPolicyVersion());
    var config = ApprovalConfigPreparedMapper.toPrepared(new ConfigBinding(1, 42, true, "config-v1", HASH,
        Map.of(source.targetRef(), source), Set.of("deleted-ref")));
    var same = PreparedApprovalTargetConfig.structurallyChecked(1, 42, true, "config-v1", HASH,
        fixture.candidates, Set.of("deleted-ref"));
    var other = PreparedApprovalTargetConfig.structurallyChecked(1, 42, true, "config-v1", HASH,
        fixture.candidates, Set.of("another-deletion"));
    var inputs = fixture.facts.stream().map(Facts::input).toList();
    var event = PreparedApprovalEvent.structurallyChecked(fixture.route(), config, fixture.sources, inputs);
    var equal = PreparedApprovalEvent.structurallyChecked(fixture.route(), same, fixture.sources, inputs);
    var changed = PreparedApprovalEvent.structurallyChecked(fixture.route(), other, fixture.sources, inputs);
    assertSame(config, event.config());
    assertEquals(Set.of("deleted-ref"), event.config().tombstones());
    assertSame(config.candidates().get("ref-1"), event.targets().get(0).candidate());
    assertEquals(event, equal);
    assertEquals(event.hashCode(), equal.hashCode());
    assertNotEquals(event, changed);
    var disabled = PreparedApprovalTargetConfig.structurallyChecked(1, 42, false, "config-v1", HASH,
        fixture.candidates, Set.of("deleted-ref"));
    assertThrows(PreparedApprovalValuesException.class,
        () -> PreparedApprovalEvent.structurallyChecked(fixture.route(), disabled, fixture.sources, inputs));
  }
}
