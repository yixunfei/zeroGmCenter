package com.gmweb.approvaltarget.owner;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static com.gmweb.approvaltarget.owner.ApprovalOwnerLocalReads.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStoreTest.BASE;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerValues.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerValuesTest.*;
import static com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.*;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalOwnerLocalReadsTest {
  private static final List<Kind> KINDS = List.of(OWNERSHIP, NETWORK, SECRET);
  private static final OwnershipRequest OWNER = ownership(42, 7);
  private static final NetworkRequest POLICY = network(42);
  private static final SecretRequest SECRET_REQUEST = new SecretRequest(42, "ref", "old");
  private static final TargetRequests ALL = requests(OWNER, POLICY, SECRET_REQUEST);
  private static final TargetRequests EMPTY = requests(null, null, null);

  @Test void lr1CopiesSameRootValuesAndClassifiesMissingTombstonesAndMismatches() {
    var fixture = active();
    var missing = withRefs("missing");
    var gone = withRefs("gone");
    var different = requests(ownership(42, 8),
        new NetworkRequest(42, POLICY.canonicalHost(), 8443, POLICY.policyRef(), POLICY.expectedVersion()),
        SECRET_REQUEST);
    var input = new ArrayList<>(List.of(ALL, missing, gone, different, EMPTY, ALL));
    var result = completed(fixture.bridge().read(42, input));
    input.clear();
    assertEquals(6, result.targets().size());
    var first = result.targets().get(0);
    assertEquals(Ownership.VALID, first.ownership());
    assertEquals(Network.APPROVED, first.network());
    assertEquals(Secret.CURRENT, first.secret());
    assertEquals(OWNER, first.ownershipBinding().orElseThrow().request());
    var table = first.addressTable().orElseThrow();
    assertSame(fixture.networkRoot.networkTables().get("table"), table);
    assertSame(table, result.targets().get(5).addressTable().orElseThrow());
    assertSame(first.networkBinding().orElseThrow(), result.targets().get(5).networkBinding().orElseThrow());
    for (int i : List.of(1, 2, 3)) {
      var negative = result.targets().get(i);
      assertEquals(Ownership.INVALID, negative.ownership());
      assertEquals(Network.DENIED, negative.network());
      assertTrue(negative.ownershipBinding().isEmpty());
      assertTrue(negative.networkBinding().isEmpty());
      assertTrue(negative.addressTable().isEmpty());
      assertEquals(i == 3 ? Secret.CURRENT : Secret.MISSING, negative.secret());
      assertEquals(i != 3, negative.secretBinding().isEmpty());
    }
    var current = result.targets().get(3).secretBinding().orElseThrow();
    assertEquals("v1", current.currentVersion());
    assertFalse(current.matchesExpectedVersion(SECRET_REQUEST));
    var empty = result.targets().get(4);
    assertEquals(Ownership.NOT_EVALUATED, empty.ownership());
    assertEquals(Network.NOT_EVALUATED, empty.network());
    assertEquals(Secret.NOT_EVALUATED, empty.secret());

    assertEquals(3, result.sources().size());
    for (Kind kind : KINDS) {
      var source = result.sources().get(kind);
      assertEquals(kind, source.kind());
      assertEquals(42, source.tenantId());
      assertEquals("scope", source.scopeId());
      assertEquals("source", source.sourceId());
      assertEquals("epoch", source.epoch());
      assertEquals(kind == NETWORK ? 2 : 1, source.semanticGeneration());
      assertEquals(kind == NETWORK ? "d2" : "d1", source.digest());
      assertEquals("SourceCopy", source.toString());
    }
    assertThrows(UnsupportedOperationException.class, () -> result.targets().clear());
    assertThrows(UnsupportedOperationException.class, () -> result.sources().clear());
    assertThrows(UnsupportedOperationException.class, () -> table.prefixes().clear());
    table.digest()[0] = 99;
    first.networkBinding().orElseThrow().addressTableDigest()[0] = 99;
    table.prefixes().get(0).prefix().network()[0] = 99;
    assertEquals(1, table.digest()[0]);
    assertEquals(1, first.networkBinding().orElseThrow().addressTableDigest()[0]);
    assertEquals(10, table.prefixes().get(0).prefix().network()[0]);
  }

  @Test void lr2OnlyTheExactOwnedReadCanSupplyFacts() throws ReflectiveOperationException {
    var fixture = active();
    var foreign = active();
    var fakeWitness = new ApprovalOwnerRead.FreshnessWitness() {};
    var fake = new ApprovalOwnerRead() {
      @Override public FreshnessWitness witness() { return fakeWitness; }
      @Override public void close() { fail("adapter does not own fake"); }
    };
    var forged = assertInstanceOf(ApprovalOwnershipMetadataOwner.Valid.class,
        ApprovalOwnershipMetadataOwner.valid(OWNER, binding(OWNER), fakeWitness));
    assertSame(fakeWitness, forged.witness());
    assertEquals(List.of("read", "toString"), Arrays.stream(ApprovalOwnerLocalReads.class.getDeclaredMethods())
        .filter(method -> Modifier.isPublic(method.getModifiers())).map(method -> method.getName()).sorted().toList());
    assertArrayEquals(new Class<?>[] {long.class, List.class},
        ApprovalOwnerLocalReads.class.getMethod("read", long.class, List.class).getParameterTypes());
    assertEquals(0, ApprovalOwnerLocalReads.class.getConstructors()[0].getParameterCount());
    for (Class<?> value : List.of(Completed.class, Unavailable.class, TargetCopy.class, SourceCopy.class, LocalRead.class))
      assertTrue(Arrays.stream(value.getDeclaredConstructors()).allMatch(c -> Modifier.isPrivate(c.getModifiers())));

    try (var local = LocalRead.open(fixture.registration(OWNERSHIP));
         var otherRead = fixture.capture(OWNERSHIP);
         var otherStore = foreign.capture(OWNERSHIP)) {
      var owned = ownedRead(local);
      assertEquals(owned.metadata(), otherRead.metadata());
      assertEquals(owned.metadata(), otherStore.metadata());
      var valid = assertInstanceOf(ApprovalOwnershipMetadataOwner.Valid.class, local.check(owned, OWNER));
      assertSame(owned.witness(), valid.witness());
      for (var bad : List.of(fake, otherRead, otherStore))
        assertInstanceOf(ApprovalOwnershipMetadataOwner.Unavailable.class, local.check(bad, OWNER));
      assertInstanceOf(ApprovalOwnershipMetadataOwner.Unavailable.class, local.check(owned, ownership(43, 7)));
      assertInstanceOf(ApprovalNetworkMetadataOwner.Unavailable.class, local.check(owned, POLICY));
      assertInstanceOf(ApprovalSecretMetadataOwner.Unavailable.class, local.metadata(owned, SECRET_REQUEST));
      local.close();
      assertInstanceOf(ApprovalOwnershipMetadataOwner.Unavailable.class, local.check(owned, OWNER));
      assertFixed(assertThrows(OwnerSnapshotException.class, local::finishRead));
    }
  }

  @Test void lr2RegistrationIsFrozenUniqueAndBoundedAndCaptureRejectsWrongTuple() {
    var fixture = active();
    var valid = fixture.registration(OWNERSHIP);
    var registrations = new ArrayList<>(List.of(valid));
    var bridge = new ApprovalOwnerLocalReads(registrations);
    registrations.clear();
    assertEquals(Ownership.VALID, completed(bridge.read(42, List.of(requests(OWNER, null, null))))
        .targets().get(0).ownership());
    assertThrows(OwnerContractException.class, () -> new ApprovalOwnerLocalReads(List.of(valid, valid)));
    assertThrows(OwnerContractException.class, () -> fixture.registration(CONFIG));
    assertThrows(OwnerContractException.class, () -> reg(fixture.store, OWNERSHIP, 0, "scope", "source", "epoch", "instance", "boot"));
    assertThrows(OwnerContractException.class, () -> reg(fixture.store, OWNERSHIP, 42, "scope", "s".repeat(65), "epoch", "instance", "boot"));
    for (int tenant = 1; tenant <= 64; tenant++)
      registrations.add(reg(fixture.store, OWNERSHIP, tenant, "scope", "source", "epoch", "instance", "boot"));
    assertDoesNotThrow(() -> new ApprovalOwnerLocalReads(registrations));
    registrations.add(reg(fixture.store, OWNERSHIP, 65, "scope", "source", "epoch", "instance", "boot"));
    assertThrows(OwnerContractException.class, () -> new ApprovalOwnerLocalReads(registrations));

    var fields = List.of("scope", "source", "epoch", "instance", "boot");
    for (int i = 0; i < fields.size(); i++) {
      var wrong = new ArrayList<>(fields);
      wrong.set(i, "wrong");
      var registration = reg(fixture.store, OWNERSHIP, 42, wrong.get(0), wrong.get(1), wrong.get(2), wrong.get(3), wrong.get(4));
      assertFixed(assertThrows(OwnerSnapshotException.class, () -> LocalRead.open(registration)));
    }
    assertFixed(assertThrows(OwnerSnapshotException.class,
        () -> LocalRead.open(reg(fixture.store, OWNERSHIP, 43, "scope", "source", "epoch", "instance", "boot"))));
    var secretOnly = new MultiOwnerFixture();
    secretOnly.publish(ApprovalOwnerSnapshotStoreTest.root(1, "d1"));
    assertFixed(assertThrows(OwnerSnapshotException.class, () -> LocalRead.open(secretOnly.registration(NETWORK))));
  }

  @Test void lr3HundredTargetsUseThreeCapturesAndFinishesWithTwentyNineSlotsOccupied() {
    var fixture = active();
    var bridge = fixture.bridge();
    var occupied = new ArrayList<ApprovalOwnerSnapshotStore.Read>();
    try {
      occupy(fixture, occupied, 29);
      fixture.clockCalls = 0;
      var result = completed(bridge.read(42, Collections.nCopies(100, ALL)));
      assertEquals(100, result.targets().size());
      assertEquals(3, result.sources().size());
      assertEquals(6, fixture.clockCalls);
      for (var target : result.targets()) {
        assertEquals(Secret.CURRENT, target.secret());
        assertSame(result.targets().get(0).addressTable().orElseThrow(), target.addressTable().orElseThrow());
      }
      unavailable(bridge.read(42, Collections.nCopies(101, ALL)));
      assertEquals(6, fixture.clockCalls);
    } finally {
      occupied.forEach(ApprovalOwnerSnapshotStore.Read::close);
    }
  }

  @Test void lr4NewSemanticPublicationMakesAProvisionalCopyFail() throws ReflectiveOperationException {
    var fixture = active();
    try (var a = LocalRead.open(fixture.registration(SECRET))) {
      var read = ownedRead(a);
      assertInstanceOf(ApprovalSecretMetadataOwner.Current.class, a.metadata(read, SECRET_REQUEST));
      fixture.mode = AdmissionMode.CONTINUOUS;
      fixture.publish(ApprovalOwnerSnapshotStoreTest.root(2, "d2", "boot", "v2", "epoch", 20));
      assertFixed(assertThrows(OwnerSnapshotException.class, a::finishRead));
      assertInstanceOf(ApprovalSecretMetadataOwner.Unavailable.class, a.metadata(read, SECRET_REQUEST));
      assertFixed(assertThrows(OwnerSnapshotException.class, a::finishRead));
    }
    var b = completed(fixture.bridge().read(42, List.of(ALL)));
    assertEquals("v2", b.targets().get(0).secretBinding().orElseThrow().currentVersion());
    assertEquals(2, b.sources().get(SECRET).semanticGeneration());
  }

  @Test void lr4RenewalDoesNotExtendAAndSuccessIsTerminalEvenAfterFence() throws ReflectiveOperationException {
    var fixture = active();
    try (var early = LocalRead.open(fixture.registration(SECRET));
         var late = LocalRead.open(fixture.registration(SECRET))) {
      var earlyRead = ownedRead(early);
      assertInstanceOf(ApprovalSecretMetadataOwner.Current.class, early.metadata(earlyRead, SECRET_REQUEST));
      assertInstanceOf(ApprovalSecretMetadataOwner.Current.class, late.metadata(ownedRead(late), SECRET_REQUEST));
      fixture.mode = AdmissionMode.CONTINUOUS;
      fixture.publish(ApprovalOwnerSnapshotStoreTest.root(1, "d1", "boot", "v1", "epoch", 20));
      early.finishRead();
      assertInstanceOf(ApprovalSecretMetadataOwner.Unavailable.class, early.metadata(earlyRead, SECRET_REQUEST));
      fixture.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted");
      assertFixed(assertThrows(OwnerSnapshotException.class, late::finishRead));
      var b = completed(fixture.bridge().read(42, List.of(requests(null, null, SECRET_REQUEST))));
      assertEquals(1, b.sources().get(SECRET).semanticGeneration());
      fixture.store.fence(SECRET);
      int before = fixture.clockCalls;
      early.finishRead();
      assertEquals(before, fixture.clockCalls);
      assertInstanceOf(ApprovalSecretMetadataOwner.Unavailable.class, early.metadata(earlyRead, SECRET_REQUEST));
      early.close();
      early.close();
      assertFixed(assertThrows(OwnerSnapshotException.class, early::finishRead));
    }
  }

  @Test void lr5And6NegativeCopyStillFinishesAndNetworkFenceDiscardsTheEntireBatch() {
    var fixture = active();
    var negative = withRefs("missing");
    assertEquals(Network.DENIED, completed(fixture.bridge().read(42, List.of(negative))).targets().get(0).network());
    fixture.clockCalls = 0;
    // First finish is for OWNERSHIP. All copies have already been made.
    fixture.onClock = () -> { if (fixture.clockCalls == 4) fixture.store.fence(NETWORK); };
    unavailable(fixture.bridge().read(42, List.of(negative)));
    assertEquals(5, fixture.clockCalls); // three captures, ownership and secret finish
    fixture.onClock = () -> {};
    assertFullQuota(fixture);
  }

  @Test void lr5And6CopyRejectionDoesNotShortCircuitOtherOwnersOrLeakHandles() {
    var fixture = active();
    var negative = requests(ownership(42, 8), null, null);
    var wrongTenant = requests(ownership(43, 7), POLICY, SECRET_REQUEST);
    for (var batch : List.of(List.of(negative, wrongTenant), List.of(wrongTenant, negative))) {
      fixture.clockCalls = 0;
      unavailable(fixture.bridge().read(42, batch));
      assertEquals(6, fixture.clockCalls);
    }
    fixture.clockCalls = 0;
    unavailable(fixture.bridge().read(42, Arrays.asList(null, new TargetRequests(null, Optional.of(POLICY),
        Optional.of(SECRET_REQUEST)), ALL)));
    assertEquals(6, fixture.clockCalls);
    assertFullQuota(fixture);
  }

  @Test void lr6PartialCaptureExhaustionStillFinishesAndReleasesAcquiredHandles() {
    var fixture = active();
    var occupied = new ArrayList<ApprovalOwnerSnapshotStore.Read>();
    try {
      occupy(fixture, occupied, 30);
      fixture.clockCalls = 0;
      unavailable(fixture.bridge().read(42, List.of(ALL)));
      assertEquals(5, fixture.clockCalls); // secret capture reaches quota check; two other reads finish
    } finally {
      occupied.forEach(ApprovalOwnerSnapshotStore.Read::close);
    }
    assertFullQuota(fixture);
  }

  @Test void lr7DefaultBridgeAndDefaultStoreAreUnavailable() {
    unavailable(new ApprovalOwnerLocalReads().read(42, List.of(ALL)));
    var allEmpty = completed(new ApprovalOwnerLocalReads().read(42, List.of(EMPTY)));
    assertTrue(allEmpty.sources().isEmpty());
    unavailable(new ApprovalOwnerLocalReads().read(0, List.of(ALL)));
    unavailable(new ApprovalOwnerLocalReads().read(42, null));
    unavailable(new ApprovalOwnerLocalReads().read(42, List.of()));
    try (var store = new ApprovalOwnerSnapshotStore()) {
      var challenge = store.beginAuthentication(SECRET);
      var closed = reg(store, SECRET, 42, "scope", "source", "epoch", challenge.instanceId(), challenge.bootNonce());
      unavailable(new ApprovalOwnerLocalReads(List.of(closed)).read(42, List.of(ALL)));
    }
    try (var context = new AnnotationConfigApplicationContext(ApprovalOwnerDefaults.class)) {
      assertTrue(context.getBeansOfType(ApprovalOwnerLocalReads.class).isEmpty());
    }
  }

  private static TargetRequests requests(OwnershipRequest ownership, NetworkRequest network, SecretRequest secret) {
    return new TargetRequests(Optional.ofNullable(ownership), Optional.ofNullable(network), Optional.ofNullable(secret));
  }

  private static TargetRequests withRefs(String ref) {
    return requests(new OwnershipRequest(42, OWNER.userId(), OWNER.targetRef(), OWNER.channel(),
        OWNER.canonicalEndpoint(), ref, OWNER.expectedVersion()),
        new NetworkRequest(42, POLICY.canonicalHost(), POLICY.port(), ref, POLICY.expectedVersion()),
        new SecretRequest(42, ref, SECRET_REQUEST.expectedVersion()));
  }

  private static Completed completed(Result result) { return assertInstanceOf(Completed.class, result); }

  private static void unavailable(Result result) {
    var value = assertInstanceOf(Unavailable.class, result);
    assertEquals("OWNER_UNAVAILABLE", value.code());
    assertEquals("Unavailable", value.toString());
  }

  private static void assertFixed(OwnerSnapshotException error) {
    assertEquals("OWNER_UNAVAILABLE", error.getMessage());
    assertEquals("OwnerSnapshotException", error.toString());
    assertNull(error.getCause());
    assertEquals(0, error.getStackTrace().length);
    assertEquals(0, error.getSuppressed().length);
  }

  // Test-only identity probe. The adapter has no handle accessor.
  private static ApprovalOwnerSnapshotStore.Read ownedRead(LocalRead local) throws ReflectiveOperationException {
    var field = LocalRead.class.getDeclaredField("read");
    field.setAccessible(true);
    return (ApprovalOwnerSnapshotStore.Read) field.get(local);
  }

  private static void occupy(MultiOwnerFixture fixture, List<ApprovalOwnerSnapshotStore.Read> handles, int count) {
    for (int i = 0; i < count; i++) handles.add(fixture.capture(KINDS.get(i % KINDS.size())));
  }

  private static void assertFullQuota(MultiOwnerFixture fixture) {
    var handles = new ArrayList<ApprovalOwnerSnapshotStore.Read>();
    try {
      for (int i = 0; i < 32; i++) handles.add(fixture.capture(OWNERSHIP));
      assertFixed(assertThrows(OwnerSnapshotException.class, () -> fixture.capture(OWNERSHIP)));
    } finally {
      handles.forEach(ApprovalOwnerSnapshotStore.Read::close);
    }
  }

  private static Registration reg(ApprovalOwnerSnapshotStore store, Kind kind, long tenant,
      String scope, String source, String epoch, String instance, String boot) {
    return new Registration(store, kind, tenant, scope, source, epoch, instance, boot);
  }

  private static MultiOwnerFixture active() {
    var fixture = new MultiOwnerFixture();
    var secret = ApprovalOwnerSnapshotStoreTest.root(1, "d1");
    fixture.publish(secret);
    fixture.publish(new Root(OWNERSHIP, "source", "epoch", 1, "d1", null,
        scope(OWNER.proofRef(), binding(OWNER)), Map.of(), secret.lease()));
    var table = new AddressTable("table-v1", new byte[] {1},
        List.of(new AddressEntry(cidr(), AddressClass.PRIVATE)));
    var policy = new NetworkBinding(POLICY, List.of(cidr()), "table", "table-v1", new byte[] {1}, NetworkState.APPROVED);
    fixture.networkRoot = new Root(NETWORK, "source", "epoch", 2, "d2", "d1",
        scope(POLICY.policyRef(), policy), Map.of("table", table), secret.lease());
    fixture.publish(fixture.networkRoot);
    fixture.clockCalls = 0;
    return fixture;
  }

  private static Map<Long, Scope> scope(String ref, Object binding) {
    return Map.of(42L, new Scope("scope", Map.of(ref, new Fact(ref, binding), "gone", new Fact("gone", null))));
  }

  private static final class MultiOwnerFixture extends ApprovalOwnerSnapshotStoreTest.Fixture {
    private final Map<Kind, Mark> marks = new EnumMap<>(Kind.class);
    private int clockCalls;
    private Root networkRoot;
    private Runnable onClock = () -> {};

    @Override public Bounds nowBounds() {
      clockCalls++;
      onClock.run();
      return super.nowBounds();
    }

    @Override public Mark load(Kind kind) { return marks.get(kind); }

    @Override public boolean compareAndAdvance(Kind kind, Mark old, Mark next) {
      if (!Objects.equals(old, marks.get(kind))) return false;
      marks.put(kind, next);
      return true;
    }

    @Override void publish(Root root) { store.publish(store.beginAuthentication(root.kind()), root); }

    Registration registration(Kind kind) {
      return reg(store, kind, 42, "scope", "source", "epoch", "instance", "boot");
    }

    ApprovalOwnerSnapshotStore.Read capture(Kind kind) {
      return store.capture(kind, 42, "scope", "source", "epoch", "instance", "boot");
    }

    ApprovalOwnerLocalReads bridge() {
      return new ApprovalOwnerLocalReads(KINDS.stream().map(this::registration).toList());
    }
  }
}
