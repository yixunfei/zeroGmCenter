package com.gmweb.service;

import com.gmweb.approvaltarget.config.ApprovalConfigValues.Absent;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigBinding;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigCandidate;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Invalid;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.InvalidCode;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.PartialCandidate;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Present;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.TenantFact;
import com.gmweb.approvaltarget.owner.ApprovalOwnerLocalReads.TargetRequests;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.NetworkRequest;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.OwnershipRequest;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.SecretRequest;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Configuration;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Network;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Ownership;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Secret;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.TargetAssessment;
import com.gmweb.service.ApprovalConfigRequestPlanner.Disabled;
import com.gmweb.service.ApprovalConfigRequestPlanner.Failure;
import com.gmweb.service.ApprovalConfigRequestPlanner.Planned;
import com.gmweb.service.ApprovalConfigRequestPlanner.TargetPlan;
import com.gmweb.service.LegacyApprovalEvent.Entry;
import com.gmweb.service.LegacyApprovalRecipients.Group;
import com.gmweb.service.LegacyApprovalRecipients.Reference;
import com.gmweb.service.UnauthorisedApprovalRoute.Binding;
import com.gmweb.service.UnauthorisedApprovalRoute.Channel;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Pure fixtures are not authenticated route or CONFIG facts. */
class ApprovalConfigRequestPlannerTest {
  private static final long TENANT = 42;
  private static final String HASH = "a".repeat(64);

  private static ConfigCandidate candidate(long tenant, long user, String ref, String channel) {
    String host = "host" + user + ".example.invalid";
    return new ConfigCandidate(tenant, user, ref, channel,
        "https://" + host + ":8443/hook/path?mode=full&x=1", host, 8443,
        "BEARER", "BEARER_V1", "secret-" + user, "secret-v2", "proof-" + user,
        "proof-v3", "policy-" + user, "network-v4");
  }

  private static ConfigCandidate candidate(int user) {
    return candidate(TENANT, user, "ref-" + user, "PRIVATE_WEBHOOK");
  }

  private static Reference reference(long tenant, long user, String ref, Channel channel, Entry entry) {
    return new Reference(tenant, user, new Binding(tenant, user, ref, channel), Set.of(Group.APPROVER), entry);
  }

  private static Reference reference(int user) {
    return reference(TENANT, user, "ref-" + user, Channel.PRIVATE_WEBHOOK, Entry.ITEM);
  }

  private static Present present(long tenant, boolean enabled, Map<String, ConfigCandidate> candidates,
      Set<String> tombstones) {
    return new Present(new ConfigBinding(1, tenant, enabled, "revision", HASH, candidates, tombstones));
  }

  private static Invalid invalid(PartialCandidate... partials) {
    Map<String, PartialCandidate> map = new LinkedHashMap<>();
    for (PartialCandidate partial : partials) map.put(partial.targetRef(), partial);
    return new Invalid(InvalidCode.STRUCTURE_INVALID, map);
  }

  private static PartialCandidate partial(ConfigCandidate c, OptionalLong user, Optional<String> channel,
      boolean proofVersion, boolean networkHost) {
    return new PartialCandidate(c.tenantId(), c.targetRef(), user, channel,
        Optional.of(c.canonicalEndpoint()), networkHost ? Optional.of(c.canonicalHost()) : Optional.empty(),
        OptionalInt.of(c.port()), Optional.of(c.authMode()), Optional.of(c.authProtocol()),
        Optional.of(c.secretRef()), Optional.of(c.secretVersion()), Optional.of(c.ownershipProofRef()),
        proofVersion ? Optional.of(c.ownershipProofVersion()) : Optional.empty(),
        Optional.of(c.networkPolicyRef()), Optional.of(c.networkPolicyVersion()));
  }

  private static PartialCandidate partial(ConfigCandidate c, boolean proofVersion, boolean networkHost) {
    return partial(c, OptionalLong.of(c.userId()), Optional.of(c.channel()), proofVersion, networkHost);
  }

  private static Planned plan(List<Reference> refs, TenantFact fact) {
    return assertInstanceOf(Planned.class, ApprovalConfigRequestPlanner.plan(TENANT, refs, fact));
  }

  private static void assertEmpty(TargetPlan target) {
    assertEquals(Configuration.INVALID, target.configuration());
    assertEquals(new TargetRequests(Optional.empty(), Optional.empty(), Optional.empty()), target.requests());
  }

  @Test void copiesEveryRequestFieldAndKeepsEachReferenceInOrder() {
    ConfigCandidate first = candidate(1), second = candidate(TENANT, 2, "ref-2", "PRIVATE_IM");
    Reference item = reference(1);
    Reference history = reference(TENANT, 1, "ref-1", Channel.PRIVATE_WEBHOOK, Entry.HISTORY);
    Reference other = reference(TENANT, 2, "ref-2", Channel.PRIVATE_IM, Entry.ITEM);
    var result = plan(List.of(other, item, history), present(TENANT, true,
        Map.of(first.targetRef(), first, second.targetRef(), second), Set.of()));
    assertEquals(3, result.targets().size());
    assertSame(other, result.targets().get(0).reference());
    assertSame(item, result.targets().get(1).reference());
    assertSame(history, result.targets().get(2).reference());
    assertEquals(Entry.ITEM, result.targets().get(1).reference().entry());
    assertEquals(Entry.HISTORY, result.targets().get(2).reference().entry());
    for (TargetPlan target : result.targets()) assertEquals(Configuration.VALID, target.configuration());
    assertEquals(ApprovalOwnerValues.Channel.PRIVATE_IM,
        result.targets().get(0).requests().ownership().orElseThrow().channel());
    TargetRequests requests = result.targets().get(1).requests();
    assertEquals(Optional.of(new OwnershipRequest(TENANT, 1, "ref-1",
        ApprovalOwnerValues.Channel.PRIVATE_WEBHOOK, "https://host1.example.invalid:8443/hook/path?mode=full&x=1",
        "proof-1", "proof-v3")), requests.ownership());
    assertEquals(Optional.of(new NetworkRequest(TENANT, "host1.example.invalid", 8443,
        "policy-1", "network-v4")), requests.network());
    assertEquals(Optional.of(new SecretRequest(TENANT, "secret-1", "secret-v2")), requests.secret());
    assertEquals(requests, result.targets().get(2).requests());
    assertEquals("Planned", result.toString());
    assertEquals("TargetPlan", result.targets().get(1).toString());
  }

  @Test void disabledAbsentMissingTombstoneAndMismatchedIdentityStayDistinct() {
    ConfigCandidate first = candidate(1);
    Reference valid = reference(1);
    Reference absent = reference(TENANT, 2, "missing", Channel.PRIVATE_WEBHOOK, Entry.ITEM);
    Reference deleted = reference(TENANT, 3, "deleted", Channel.PRIVATE_WEBHOOK, Entry.ITEM);
    Reference wrongUser = reference(TENANT, 4, "ref-1", Channel.PRIVATE_WEBHOOK, Entry.ITEM);
    Reference wrongChannel = reference(TENANT, 1, "ref-1", Channel.PRIVATE_IM, Entry.ITEM);
    List<Reference> refs = List.of(absent, valid, deleted, wrongUser, wrongChannel);
    var disabled = ApprovalConfigRequestPlanner.plan(TENANT, refs,
        present(TENANT, false, Map.of(first.targetRef(), first), Set.of("deleted")));
    assertInstanceOf(Disabled.class, disabled);
    assertEquals("Disabled", disabled.toString());
    var noTenant = plan(refs, new Absent());
    assertEquals(refs.size(), noTenant.targets().size());
    noTenant.targets().forEach(ApprovalConfigRequestPlannerTest::assertEmpty);
    var enabled = plan(refs, present(TENANT, true, Map.of(first.targetRef(), first), Set.of("deleted")));
    assertEmpty(enabled.targets().get(0));
    assertEquals(Configuration.VALID, enabled.targets().get(1).configuration());
    assertEmpty(enabled.targets().get(2));
    assertEmpty(enabled.targets().get(3));
    assertEmpty(enabled.targets().get(4));
  }

  @Test void partialDependenciesAreSelectedIndependentlyAcrossTargets() {
    ConfigCandidate one = candidate(1), two = candidate(2), three = candidate(3), four = candidate(4);
    PartialCandidate missingProofVersion = partial(one, false, true);
    PartialCandidate missingNetworkHost = partial(two, true, false);
    PartialCandidate unknownUser = partial(three, OptionalLong.empty(), Optional.of(three.channel()), true, true);
    var result = plan(List.of(reference(1), reference(2), reference(3), reference(4)),
        invalid(missingProofVersion, missingNetworkHost, unknownUser, partial(four, true, true)));
    result.targets().forEach(target -> assertEquals(Configuration.INVALID, target.configuration()));
    TargetRequests first = result.targets().get(0).requests();
    assertTrue(first.ownership().isEmpty());
    assertEquals(Optional.of(new NetworkRequest(TENANT, one.canonicalHost(), one.port(),
        one.networkPolicyRef(), one.networkPolicyVersion())), first.network());
    assertEquals(Optional.of(new SecretRequest(TENANT, one.secretRef(), one.secretVersion())), first.secret());
    TargetRequests second = result.targets().get(1).requests();
    assertEquals(Optional.of(new OwnershipRequest(TENANT, two.userId(), two.targetRef(),
        ApprovalOwnerValues.Channel.PRIVATE_WEBHOOK, two.canonicalEndpoint(), two.ownershipProofRef(),
        two.ownershipProofVersion())), second.ownership());
    assertTrue(second.network().isEmpty());
    assertEquals(Optional.of(new SecretRequest(TENANT, two.secretRef(), two.secretVersion())), second.secret());
    assertEmpty(result.targets().get(2));
    TargetRequests last = result.targets().get(3).requests();
    assertTrue(last.ownership().isPresent());
    assertTrue(last.network().isPresent());
    assertTrue(last.secret().isPresent());
  }

  @Test void partialNeedsExactTenantUserRefAndChannelBeforeAnyRequest() {
    ConfigCandidate two = candidate(2), three = candidate(3), four = candidate(4);
    var foreign = candidate(43, 1, "ref-1", "PRIVATE_WEBHOOK");
    PartialCandidate wrongUser = partial(two, OptionalLong.of(9), Optional.of(two.channel()), true, true);
    PartialCandidate wrongChannel = partial(three, OptionalLong.of(3), Optional.of("PRIVATE_IM"), true, true);
    PartialCandidate unknownChannel = partial(four, OptionalLong.of(4), Optional.empty(), true, true);
    var result = plan(List.of(reference(1), reference(2), reference(3), reference(4)),
        invalid(partial(foreign, true, true), wrongUser, wrongChannel, unknownChannel));
    result.targets().forEach(ApprovalConfigRequestPlannerTest::assertEmpty);
    var wrongRef = plan(List.of(reference(1)), invalid(partial(candidate(2), true, true)));
    assertEmpty(wrongRef.targets().get(0));
  }

  @Test void freezesReferencesRejectsOversizeBeforeIterationAndGuardsDuringCopy() {
    Reference ref = reference(1);
    List<Reference> mutable = new ArrayList<>(Collections.nCopies(100, ref));
    Planned result = plan(mutable, present(TENANT, true, Map.of("ref-1", candidate(1)), Set.of()));
    mutable.clear();
    assertEquals(100, result.targets().size());
    assertSame(ref, result.targets().get(99).reference());
    assertThrows(UnsupportedOperationException.class, () -> result.targets().clear());
    assertThrows(Failure.class, () -> plan(Collections.nCopies(101, ref), new Absent()));
    List<Reference> oversized = new AbstractList<>() {
      @Override public int size() { return 101; }
      @Override public Reference get(int index) { throw new AssertionError("must not inspect entries"); }
      @Override public Iterator<Reference> iterator() { throw new AssertionError("must not iterate"); }
    };
    assertThrows(Failure.class, () -> plan(oversized, new Absent()));
    List<Reference> misleading = new AbstractList<>() {
      @Override public int size() { return 1; }
      @Override public Reference get(int index) { return ref; }
      @Override public Iterator<Reference> iterator() { return Collections.nCopies(101, ref).iterator(); }
    };
    assertThrows(Failure.class, () -> plan(misleading, new Absent()));
    List<Reference> shortIterator = new AbstractList<>() {
      @Override public int size() { return 1; }
      @Override public Reference get(int index) { return ref; }
      @Override public Iterator<Reference> iterator() { return Collections.emptyIterator(); }
    };
    assertThrows(Failure.class, () -> plan(shortIterator, new Absent()));
  }

  @Test void rejectsIllegalInputsAndSanitizesUnexpectedCopyFailure() {
    Reference ref = reference(1);
    assertThrows(Failure.class, () -> ApprovalConfigRequestPlanner.plan(0, List.of(ref), new Absent()));
    assertThrows(Failure.class, () -> ApprovalConfigRequestPlanner.plan(TENANT, null, new Absent()));
    assertThrows(Failure.class, () -> ApprovalConfigRequestPlanner.plan(TENANT, List.of(ref), null));
    assertThrows(Failure.class, () -> plan(List.of(), new Absent()));
    List<Reference> withNull = new ArrayList<>(); withNull.add(null);
    assertThrows(Failure.class, () -> plan(withNull, new Absent()));
    assertThrows(Failure.class, () -> plan(List.of(reference(43, 1, "ref-1", Channel.PRIVATE_WEBHOOK, Entry.ITEM)),
        new Absent()));
    assertThrows(Failure.class, () -> plan(List.of(ref), present(43, false, Map.of(), Set.of())));
    assertThrows(Failure.class, () -> plan(List.of(reference(TENANT, 0, "ref", Channel.PRIVATE_IM, Entry.ITEM)),
        new Absent()));
    assertThrows(Failure.class, () -> plan(List.of(reference(TENANT, 1, null, Channel.PRIVATE_IM, Entry.ITEM)),
        new Absent()));
    assertThrows(Failure.class, () -> plan(List.of(reference(TENANT, 1, " ", Channel.PRIVATE_IM, Entry.ITEM)),
        new Absent()));
    assertThrows(Failure.class, () -> plan(List.of(reference(TENANT, 1, "r".repeat(129), Channel.PRIVATE_IM,
        Entry.ITEM)), new Absent()));
    assertThrows(Failure.class, () -> plan(List.of(reference(TENANT, 1, "ref", null, Entry.ITEM)), new Absent()));
    assertThrows(IllegalArgumentException.class, () -> new Reference(TENANT, 1,
        new Binding(TENANT, 2, "ref", Channel.PRIVATE_IM), Set.of(Group.APPROVER), Entry.ITEM));
    List<Reference> failing = new AbstractList<>() {
      @Override public int size() { return 1; }
      @Override public Reference get(int index) { throw new IllegalStateException("sensitive-marker"); }
      @Override public Iterator<Reference> iterator() { throw new IllegalStateException("sensitive-marker"); }
    };
    Failure failure = assertThrows(Failure.class, () -> plan(failing, new Absent()));
    assertEquals("CONFIG_REQUEST_PLAN_FAILED", failure.getMessage());
    assertEquals("Failure", failure.toString());
    assertNull(failure.getCause());
    assertEquals(0, failure.getStackTrace().length);
    assertEquals(0, failure.getSuppressed().length);
  }

  @Test void invalidDoesNotMaskAnotherTargetsUnavailableAtLaterReduction() {
    var planned = plan(List.of(reference(1), reference(2)),
        present(TENANT, true, Map.of("ref-2", candidate(2)), Set.of()));
    assertEmpty(planned.targets().get(0));
    assertEquals(Configuration.VALID, planned.targets().get(1).configuration());
    var assessments = List.of(
        new TargetAssessment(planned.targets().get(0).configuration(), Ownership.NOT_EVALUATED,
            Network.NOT_EVALUATED, Secret.NOT_EVALUATED),
        new TargetAssessment(planned.targets().get(1).configuration(), Ownership.VALID,
            Network.UNAVAILABLE, Secret.CURRENT));
    assertEquals(ApprovalTargetDecisionReducer.Decision.PREPARE_FAILED,
        ApprovalTargetDecisionReducer.reduce(assessments));
  }
}
