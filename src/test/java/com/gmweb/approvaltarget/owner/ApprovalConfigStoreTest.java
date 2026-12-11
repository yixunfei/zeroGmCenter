package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.config.ApprovalConfigDecoder;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.*;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStoreTest.BASE;

class ApprovalConfigStoreTest {
  private static final int MAX = 1_048_576;
  private static final byte[] PROOF = {7};

  /** Test-only control: deliberately no cryptographic or durable authority. */
  static final class Fixture implements Admission, ConfigAdmission, Clock, HighWatermark, ConfigHighWatermark {
    final Map<Kind, Mark> marks = new EnumMap<>(Kind.class);
    final ApprovalOwnerSnapshotStore store;
    volatile ConfigMark configMark;
    volatile Bounds time = new Bounds(BASE, BASE.plusSeconds(1), 1, "trusted");
    volatile AdmissionMode mode = AdmissionMode.BOOTSTRAP;
    volatile boolean failCas, throwCas, rejectProof;
    volatile CountDownLatch entered, release;
    int authCalls, casCalls, genericConfigCalls;
    Fixture() { this("boot"); }
    Fixture(String boot) { store = new ApprovalOwnerSnapshotStore("instance", boot, this, this, this, this, this); }
    public AdmissionMode authenticate(Challenge c, Root r, Root continuous, Mark persisted) { return mode; }
    public AdmissionMode authenticate(Challenge c, Root r, ConfigProof p, Root continuous, ConfigMark persisted) {
      authCalls++;
      if (rejectProof || c.kind() != Kind.CONFIG || p.bytesCopy().length == 0 || p.bytesCopy()[0] != 7)
        throw new IllegalStateException("PRIVATE-CAUSE");
      return mode;
    }
    public Bounds nowBounds() { return time; }
    public Mark load(Kind kind) {
      if (kind == Kind.CONFIG) { genericConfigCalls++; throw new AssertionError(); }
      return marks.get(kind);
    }
    public boolean compareAndAdvance(Kind kind, Mark expected, Mark next) {
      if (kind == Kind.CONFIG) { genericConfigCalls++; throw new AssertionError(); }
      if (!Objects.equals(marks.get(kind), expected)) return false;
      marks.put(kind, next); return true;
    }
    public ConfigMark loadConfig() { return configMark; }
    public boolean compareAndAdvanceConfig(ConfigMark expected, ConfigMark next) {
      casCalls++;
      CountDownLatch signal = entered, wait = release;
      if (signal != null) {
        signal.countDown();
        try { if (!wait.await(10, TimeUnit.SECONDS)) throw new IllegalStateException(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(); }
      }
      if (throwCas) throw new IllegalStateException("PRIVATE-CAUSE");
      if (failCas || !Objects.equals(expected, configMark)) return false;
      configMark = next; return true;
    }
    void publish(Root r) { publish(store.beginAuthentication(Kind.CONFIG), r); }
    void publish(Challenge cycle, Root r) {
      var pair = paired(r, PROOF);
      store.publishConfig(cycle, pair.root(), pair.proof());
    }
    ApprovalOwnerSnapshotStore.Read read(long tenant) {
      return store.capture(Kind.CONFIG, tenant, "scope-" + tenant, "source", "epoch", "instance", "boot");
    }
    @Override public String toString() { return "TestConfigSource"; }
  }

  record Slot(long tenant, boolean present, List<String> deleted) {
    @Override public String toString() { return "TestConfigSlot"; }
  }
  private static Slot present(long tenant, String... deleted) { return new Slot(tenant, true, List.of(deleted)); }
  private static Slot absent(long tenant) { return new Slot(tenant, false, List.of()); }
  private static void write(DataOutputStream out, String value) throws IOException {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8); out.writeInt(bytes.length); out.write(bytes);
  }
  private static byte[] envelope(String yaml, Slot... slots) {
    try {
      var bytes = new ByteArrayOutputStream(); var out = new DataOutputStream(bytes);
      out.writeBytes("GMC1"); out.writeInt(slots.length);
      for (var slot : slots) {
        out.writeLong(slot.tenant()); write(out, "scope-" + slot.tenant()); out.writeByte(1);
        out.writeByte(slot.present() ? 1 : 0); out.writeInt(slot.deleted().size());
        for (String ref : slot.deleted()) write(out, ref);
      }
      write(out, yaml); out.flush(); return bytes.toByteArray();
    } catch (IOException impossible) { throw new AssertionError(impossible); }
  }
  private static String target(String host) {
    return "      'target-a':\n        tenantId: 42\n        userId: 7\n        targetRef: 'target-a'\n"
        + "        channel: PRIVATE_WEBHOOK\n        endpoint: 'https://" + host + "/hook'\n"
        + "        allowedHost: '" + host + "'\n        secretRef: 'secret-a'\n        secretVersion: 's1'\n"
        + "        authMode: BEARER\n        authProtocol: BEARER_V1\n        ownershipProofRef: 'proof-a'\n"
        + "        ownershipProofVersion: 'p1'\n        networkPolicyRef: 'network-a'\n        networkPolicyVersion: 'n1'\n";
  }
  private static String doc(String host, String revision) {
    return "schemaVersion: 1\ntenants:\n  '42':\n    enabled: true\n    revision: '" + revision
        + "'\n    targets:\n" + target(host)
        + "  '43':\n    enabled: false\n    revision: 'rev-disabled'\n    targets: {}\n"
        + "  '45':\n    enabled: true\n    revision: 'rev-invalid'\n    targets:\n"
        + target("bad.example.invalid").replace("tenantId: 42", "tenantId: 45")
            .replace("'target-a'", "'target-b'").replace("        ownershipProofVersion: 'p1'\n", "");
  }
  private static byte[] payload(String host, String revision, String... deleted) {
    return envelope(doc(host, revision), present(42, deleted), present(43), absent(44), present(45));
  }
  private static Map<Long, Scope> scopes(byte[] data) {
    Map<Long, Scope> result = new LinkedHashMap<>();
    ApprovalConfigDecoder.decode(data).tenants().forEach((id, slot) ->
        result.put(id, new Scope(slot.scopeId(), Map.of(), slot.fact())));
    return result;
  }
  private static Root root(byte[] data, long generation, String digest, int until) {
    return root(data, scopes(data), generation, digest, until, "boot");
  }
  private static Root root(byte[] data, Map<Long, Scope> slots, long generation, String digest, int until, String boot) {
    return new Root(Kind.CONFIG, "source", "epoch", generation, digest, generation == 1 ? null : "d1",
        slots, Map.of(), new Lease("lease", "instance", boot, "trusted", BASE, BASE.plusSeconds(until)),
        ConfigPayload.boundedCopy(data));
  }
  private record TestPublication(Root root, ConfigProof proof) {
    @Override public String toString() { return "TestPublication"; }
  }
  private static Root withPayload(Root root, ConfigPayload payload) {
    return new Root(root.kind(), root.sourceId(), root.epoch(), root.generation(), root.digest(), root.parentDigest(),
        root.tenants(), root.networkTables(), root.lease(), payload);
  }
  private static TestPublication paired(Root root, byte[] proof) {
    var input = ConfigInput.boundedCopy(root.configPayload().bytesCopy(), proof);
    return new TestPublication(withPayload(root, input.payload()), input.proof());
  }
  private static void unavailable(Runnable work) {
    var e = assertThrows(OwnerSnapshotException.class, work::run);
    assertEquals("OWNER_UNAVAILABLE", e.getMessage()); assertEquals("OwnerSnapshotException", e.toString());
    assertNull(e.getCause()); assertEquals(0, e.getStackTrace().length); assertEquals(0, e.getSuppressed().length);
  }

  @Test void oldPublishCannotAdmitConfigWithoutItsProof() {
    Fixture f = new Fixture(); var candidate = root(payload("a.example.invalid", "rev-1"), 1, "d1", 10);
    unavailable(() -> f.store.publish(f.store.beginAuthentication(Kind.CONFIG), candidate));
    assertNull(f.configMark); assertEquals(0, f.genericConfigCalls); assertEquals(0, f.authCalls);
  }

  @Test void independentlyFrozenInputsCannotBePublished() {
    Fixture f = new Fixture();
    Root candidate = root(payload("a.example.invalid", "rev-1"), 1, "d1", 10);
    unavailable(() -> f.store.publishConfig(f.store.beginAuthentication(Kind.CONFIG), candidate,
        ConfigProof.boundedCopy(PROOF)));
    assertEquals(0, f.authCalls); assertEquals(0, f.casCalls);
  }

  @Test void completeSlotsAndMetadataAreFromTheSameFixedRead() {
    byte[] data = payload("a.example.invalid", "rev-1", "deleted"); Fixture f = new Fixture();
    Root candidate = root(data, 1, "d1", 10); f.publish(candidate);
    for (long id : new long[] {42, 43, 44, 45}) {
      try (var read = f.read(id)) {
        var copy = read.configValues(); var meta = copy.metadata();
        assertEquals(candidate.tenants().get(id).configFact(), copy.fact());
        assertEquals(Kind.CONFIG, meta.kind()); assertEquals(id, meta.tenantId());
        assertEquals("scope-" + id, meta.scopeId()); assertEquals("source", meta.sourceId());
        assertEquals("epoch", meta.epoch()); assertEquals(1, meta.semanticGeneration()); assertEquals("d1", meta.digest());
        assertEquals("ConfigReadCopy", copy.toString()); read.finishRead(); read.finishRead();
        if (id == 42) assertEquals(Set.of("deleted"), ((Present) copy.fact()).binding().tombstones());
        if (id == 43) assertFalse(((Present) copy.fact()).binding().enabled());
        if (id == 44) assertInstanceOf(Absent.class, copy.fact());
        if (id == 45) assertFalse(((Invalid) copy.fact()).partials().isEmpty());
      }
    }
    unavailable(() -> f.read(46));
    unavailable(() -> f.store.capture(Kind.CONFIG, 42, "wrong", "source", "epoch", "instance", "boot"));
    assertEquals(0, f.genericConfigCalls);
  }

  @Test void boundCopiesAndCombinedInputLimitBeforeAuthentication() {
    byte[] data = payload("a.example.invalid", "rev-1"); byte[] original = data.clone();
    ConfigPayload a = ConfigPayload.boundedCopy(data), b = ConfigPayload.boundedCopy(data);
    ConfigProof proof = ConfigProof.boundedCopy(new byte[] {7, 8});
    Arrays.fill(data, (byte) 0); a.bytesCopy()[0] = 0; proof.bytesCopy()[0] = 0;
    assertArrayEquals(original, a.bytesCopy()); assertEquals(a, b); assertEquals(a.hashCode(), b.hashCode());
    assertArrayEquals(new byte[] {7, 8}, proof.bytesCopy());
    assertEquals("ConfigPayload", a.toString()); assertEquals("ConfigProof", proof.toString());
    assertThrows(OwnerContractException.class, () -> ConfigPayload.boundedCopy(new byte[MAX + 1]));
    assertThrows(OwnerContractException.class, () -> ConfigProof.boundedCopy(new byte[MAX + 1]));
    Fixture f = new Fixture(); Root root = root(original, 1, "d1", 10);
    byte[] exact = new byte[MAX - original.length]; exact[0] = 7;
    byte[] mutablePayload = original.clone();
    var input = ConfigInput.boundedCopy(mutablePayload, exact);
    Root pairedRoot = withPayload(root, input.payload());
    Arrays.fill(mutablePayload, (byte) 0); Arrays.fill(exact, (byte) 0);
    assertEquals(7, input.proof().bytesCopy()[0]); assertArrayEquals(original, input.payload().bytesCopy());
    assertEquals("ConfigInput", input.toString());
    f.store.publishConfig(f.store.beginAuthentication(Kind.CONFIG), pairedRoot, input.proof());
    assertSame(input.payload(), f.configMark.semanticPayload());
    byte[] excess = new byte[MAX - original.length + 1]; excess[0] = 7;
    assertThrows(OwnerContractException.class, () -> ConfigInput.boundedCopy(original, excess));
    assertThrows(OwnerContractException.class, () -> ConfigInput.boundedCopy(null, PROOF));
    assertThrows(OwnerContractException.class, () -> ConfigInput.boundedCopy(original, null));
    var other = ConfigInput.boundedCopy(original, PROOF);
    Fixture mismatch = new Fixture();
    unavailable(() -> mismatch.store.publishConfig(mismatch.store.beginAuthentication(Kind.CONFIG), pairedRoot, other.proof()));
    assertEquals(0, mismatch.authCalls); assertEquals(0, mismatch.casCalls);
  }

  @Test void rejectsPayloadProjectionSpliceAndIncompleteOrWrongManifest() {
    byte[] a = payload("a.example.invalid", "rev-1"), b = payload("b.example.invalid", "rev-1");
    Map<Long, Scope> wrong = new LinkedHashMap<>(scopes(a));
    List<Root> invalid = new ArrayList<>();
    invalid.add(root(b, wrong, 1, "d1", 10, "boot")); // same mark/revision, different endpoint
    wrong = new LinkedHashMap<>(scopes(a)); wrong.remove(44L); invalid.add(root(a, wrong, 1, "d1", 10, "boot"));
    wrong = new LinkedHashMap<>(scopes(a)); var s = wrong.get(42L);
    wrong.put(42L, new Scope("wrong-scope", Map.of(), s.configFact()));
    invalid.add(root(a, wrong, 1, "d1", 10, "boot"));
    byte[] corrupt = a.clone(); corrupt[3] = '2'; invalid.add(root(corrupt, scopes(a), 1, "d1", 10, "boot"));
    for (Root r : invalid) {
      Fixture f = new Fixture(); unavailable(() -> f.publish(r));
      assertEquals(0, f.authCalls); assertEquals(0, f.casCalls); unavailable(() -> f.read(42));
    }
    var good = scopes(a); var lease = root(a, 1, "d1", 10).lease();
    assertThrows(OwnerContractException.class, () -> new Root(Kind.CONFIG, "source", "epoch", 1, "d1", null,
        good, Map.of(), lease));
    assertThrows(OwnerContractException.class, () -> new Root(Kind.SECRET, "source", "epoch", 1, "d1", null,
        good, Map.of(), lease, ConfigPayload.boundedCopy(a)));
    var withFact = Map.of(42L, new Scope("scope-42", Map.of("x", new Fact("x", null)), good.get(42L).configFact()));
    assertThrows(OwnerContractException.class, () -> root(a, withFact, 1, "d1", 10, "boot"));
    assertThrows(OwnerContractException.class, () -> root(a, Map.of(42L, new Scope("scope-42", Map.of())), 1, "d1", 10, "boot"));
  }

  @Test void renewalAndRestartRequireIdenticalBytesAndOriginalLease() {
    byte[] a = payload("a.example.invalid", "rev-1");
    byte[] differentEncoding = envelope(doc("a.example.invalid", "rev-1") + "\n",
        present(42), present(43), absent(44), present(45));
    assertEquals(scopes(a), scopes(differentEncoding));
    Fixture f = new Fixture(); f.publish(root(a, 1, "d1", 10)); f.mode = AdmissionMode.CONTINUOUS;
    try (var early = f.read(42); var expires = f.read(42)) {
      var staged = early.configValues(); f.publish(root(a, 1, "d1", 20)); early.finishRead();
      try (var renewed = f.read(42)) { assertEquals(staged.metadata(), renewed.configValues().metadata()); }
      f.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted");
      unavailable(expires::finishRead); unavailable(expires::configValues);
      try (var fresh = f.read(42)) { fresh.configValues(); fresh.finishRead(); }
    }
    unavailable(() -> f.publish(root(differentEncoding, 1, "d1", 20)));
    Fixture reboot = new Fixture("newboot"); reboot.configMark = f.configMark;
    unavailable(() -> reboot.publish(root(differentEncoding, scopes(differentEncoding), 1, "d1", 20, "newboot")));
    reboot.publish(root(a, scopes(a), 1, "d1", 20, "newboot"));
    try (var read = reboot.store.capture(Kind.CONFIG, 42, "scope-42", "source", "epoch", "instance", "newboot")) {
      read.configValues(); read.finishRead();
    }
  }

  @Test void sameRevisionChangedCandidateOrTombstoneRejectedAndNewRevisionFences() {
    byte[] a = payload("a.example.invalid", "rev-1");
    for (byte[] changed : List.of(payload("b.example.invalid", "rev-1"), payload("a.example.invalid", "rev-1", "deleted"))) {
      Fixture f = new Fixture(); f.publish(root(a, 1, "d1", 10)); f.mode = AdmissionMode.CONTINUOUS;
      try (var old = f.read(42)) {
        old.configValues(); unavailable(() -> f.publish(root(changed, 2, "d2", 20)));
        unavailable(old::finishRead); unavailable(() -> f.read(42));
      }
    }
    Fixture f = new Fixture(); f.publish(root(a, 1, "d1", 10)); f.mode = AdmissionMode.CONTINUOUS;
    try (var old = f.read(42)) {
      old.configValues(); f.publish(root(payload("b.example.invalid", "rev-2"), 2, "d2", 20));
      unavailable(old::finishRead);
      try (var fresh = f.read(42)) { assertEquals(2, fresh.configValues().metadata().semanticGeneration()); fresh.finishRead(); }
    }
  }

  @Test void casConflictExceptionAndDefaultAdaptersFailClosed() {
    byte[] a = payload("a.example.invalid", "rev-1"); Root root = root(a, 1, "d1", 10);
    for (int scenario = 0; scenario < 3; scenario++) {
      Fixture f = new Fixture(); f.failCas = scenario == 0; f.throwCas = scenario == 1; f.rejectProof = scenario == 2;
      unavailable(() -> f.publish(root)); unavailable(() -> f.read(42)); assertNull(f.configMark);
    }
    var defaults = new ApprovalOwnerSnapshotStore(); var cycle = defaults.beginAuthentication(Kind.CONFIG);
    Root matching = new Root(Kind.CONFIG, "source", "epoch", 1, "d1", null, scopes(a), Map.of(),
        new Lease("lease", cycle.instanceId(), cycle.bootNonce(), "trusted", BASE, BASE.plusSeconds(10)),
        ConfigPayload.boundedCopy(a));
    var defaultPair = paired(matching, PROOF);
    unavailable(() -> defaults.publishConfig(cycle, defaultPair.root(), defaultPair.proof())); defaults.close();
    unavailable(() -> new UnavailableConfigAdmission().authenticate(null, null, null, null, null));
    unavailable(() -> new UnavailableConfigHighWatermark().loadConfig());
    unavailable(() -> new UnavailableConfigHighWatermark().compareAndAdvanceConfig(null, null));
    Fixture f = new Fixture();
    var oldSeam = new ApprovalOwnerSnapshotStore("instance", "boot", f, f, f);
    var oldPair = paired(root, PROOF);
    unavailable(() -> oldSeam.publishConfig(oldSeam.beginAuthentication(Kind.CONFIG), oldPair.root(), oldPair.proof()));
  }

  @Test void casFenceCloseAndSupersededCycleCannotReopenOrCloseNewer() throws Exception {
    byte[] a = payload("a.example.invalid", "rev-1");
    for (int scenario = 0; scenario < 3; scenario++) {
      Fixture f = new Fixture(); f.publish(root(a, 1, "d1", 10)); f.mode = AdmissionMode.CONTINUOUS;
      var cycle = f.store.beginAuthentication(Kind.CONFIG);
      f.entered = new CountDownLatch(1); f.release = new CountDownLatch(1);
      ExecutorService pool = Executors.newSingleThreadExecutor();
      try {
        Future<?> pending = pool.submit(() -> unavailable(() -> f.publish(cycle, root(a, 1, "d1", 20))));
        assertTrue(f.entered.await(10, TimeUnit.SECONDS));
        Challenge newer = null;
        if (scenario == 0) f.store.fence(Kind.CONFIG);
        if (scenario == 1) f.store.close();
        if (scenario == 2) newer = f.store.beginAuthentication(Kind.CONFIG);
        f.release.countDown(); pending.get(10, TimeUnit.SECONDS);
        if (scenario == 2) {
          f.entered = null; f.release = null;
          f.publish(newer, root(a, 1, "d1", 20));
          try (var current = f.read(42)) { current.finishRead(); }
          unavailable(() -> f.publish(cycle, root(a, 1, "d1", 20)));
          try (var current = f.read(42)) { current.finishRead(); }
        } else unavailable(() -> f.read(42));
      } finally {
        if (f.release != null) f.release.countDown();
        pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); f.store.close();
      }
    }
  }

  @Test void allKindsShareTheThirtyTwoReadLimitAndRelease() {
    Fixture f = new Fixture(); f.publish(root(payload("a.example.invalid", "rev-1"), 1, "d1", 10));
    f.store.publish(f.store.beginAuthentication(Kind.SECRET), ApprovalOwnerSnapshotStoreTest.root(1, "d1"));
    var handles = new ArrayList<ApprovalOwnerSnapshotStore.Read>();
    try {
      for (int i = 0; i < 16; i++) {
        handles.add(f.read(42));
        handles.add(f.store.capture(Kind.SECRET, 42, "scope", "source", "epoch", "instance", "boot"));
      }
      unavailable(() -> f.read(42)); unavailable(() -> handles.get(1).configValues());
      handles.get(0).close(); handles.get(0).close();
      try (var next = f.read(44)) { assertInstanceOf(Absent.class, next.configValues().fact()); next.finishRead(); }
      unavailable(handles.get(0)::configValues);
    } finally { handles.forEach(ApprovalOwnerSnapshotStore.Read::close); f.store.close(); }
  }

  @Test void completeSixtyFourAbsentSlotsAndSixtyFifthIsRejected() {
    Slot[] slots = new Slot[64];
    for (int i = 0; i < slots.length; i++) slots[i] = absent(i + 1);
    byte[] data = envelope("schemaVersion: 1\ntenants: {}\n", slots);
    Fixture f = new Fixture(); f.publish(root(data, 1, "d1", 10));
    try (var read = f.read(64)) { assertInstanceOf(Absent.class, read.configValues().fact()); read.finishRead(); }
    Map<Long, Scope> tooMany = new HashMap<>(scopes(data));
    tooMany.put(65L, new Scope("scope-65", Map.of(), new Absent()));
    assertThrows(OwnerContractException.class, () -> root(data, tooMany, 1, "d1", 10, "boot"));
  }
}
