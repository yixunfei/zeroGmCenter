package com.gmweb.approvaltarget.owner;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerValues.*;

class ApprovalOwnerSnapshotStoreTest {
  static final Instant BASE = Instant.parse("2026-11-02T00:00:00Z");
  static final Kind K = Kind.SECRET;
  static class Fixture implements Admission, Clock, HighWatermark {
    Mark mark;
    Bounds time = new Bounds(BASE, BASE.plusSeconds(1), 1, "trusted");
    AdmissionMode mode = AdmissionMode.BOOTSTRAP;
    boolean reject, failPersistence, failClock;
    final List<String> calls = new ArrayList<>();
    CountDownLatch entered, release, admissionEntered, admissionRelease;
    final ApprovalOwnerSnapshotStore store;
    Fixture() { this("boot"); }
    Fixture(String boot) { store = new ApprovalOwnerSnapshotStore("instance", boot, this, this, this); }
    public AdmissionMode authenticate(Challenge c, Root r, Root active, Mark old) {
      calls.add("authenticate");
      if (reject) throw new IllegalStateException("SECRET-SENTINEL");
      if (admissionEntered != null) {
        admissionEntered.countDown();
        try { if (!admissionRelease.await(10, TimeUnit.SECONDS)) throw new IllegalStateException(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(); }
      }
      return mode;
    }
    public Bounds nowBounds() {
      if (failClock) throw new IllegalStateException("SECRET-SENTINEL");
      return time;
    }
    public Mark load(Kind kind) { calls.add("load"); return mark; }
    public boolean compareAndAdvance(Kind kind, Mark old, Mark next) {
      calls.add("persist");
      if (entered != null) {
        entered.countDown();
        try { if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(); }
      }
      if (failPersistence) return false;
      if (!Objects.equals(mark, old)) return false;
      mark = next; return true;
    }
    void publish(Root r) { store.publish(store.beginAuthentication(K), r); }
    ApprovalOwnerSnapshotStore.Read read() { return store.capture(K, 42, "scope", "source", "epoch", "instance", "boot"); }
    @Override public String toString() { return "TestOwnerSource"; }
  }
  static SecretBinding secret(String version) {
    return new SecretBinding(42, "ref", version, "acl", SecretState.ACTIVE, ExactVersionCapability.IMMUTABLE_EXACT);
  }
  static Root root(long generation, String digest) { return root(generation, digest, "boot", "v1", "epoch", 10); }
  static Root root(long generation, String digest, String boot, String version, String epoch, int until) {
    return new Root(K, "source", epoch, generation, digest, generation == 1 ? null : "d1",
        Map.of(42L, new Scope("scope", Map.of("ref", new Fact("ref", secret(version)), "gone", new Fact("gone", null)))),
        Map.of(),
        new Lease("lease", "instance", boot, "trusted", BASE, BASE.plusSeconds(until)));
  }
  @Test void fullScopeReadSameRootAndIdempotentTerminalFinish() {
    Fixture f = new Fixture(); f.publish(root(1, "d1"));
    assertEquals(List.of("load", "authenticate", "persist"), f.calls);
    try (var a = f.read()) {
      var witness = a.witness(); assertSame(witness, a.witness());
      assertEquals("v1", ((SecretBinding) a.fact("ref").binding()).currentVersion());
      assertNull(a.fact("unknown")); assertNull(a.fact("gone").binding());
      a.finishRead(); f.store.fence(K); a.finishRead();
      assertEquals("OwnerSnapshotRead", a.toString());
    }
    assertThrows(OwnerSnapshotException.class, f::read);
  }
  @Test void scopeSourceEpochTenantBootAndAuthenticationCannotBeForged() {
    Fixture f = new Fixture(); f.publish(root(1, "d1"));
    for (String[] v : new String[][] {{"wrong", "source", "epoch", "instance", "boot"},
        {"scope", "wrong", "epoch", "instance", "boot"}, {"scope", "source", "wrong", "instance", "boot"},
        {"scope", "source", "epoch", "wrong", "boot"}, {"scope", "source", "epoch", "instance", "wrong"}}) {
      assertThrows(OwnerSnapshotException.class, () -> f.store.capture(K, 42, v[0], v[1], v[2], v[3], v[4]));
    }
    assertThrows(OwnerSnapshotException.class, () -> f.store.capture(K, 43, "scope", "source", "epoch", "instance", "boot"));
    assertThrows(OwnerSnapshotException.class, () -> f.store.publish(null, root(1, "d1")));
    f.reject = true;
    var e = assertThrows(OwnerSnapshotException.class, () -> f.publish(root(2, "d2")));
    assertEquals("OWNER_UNAVAILABLE", e.getMessage()); assertNull(e.getCause()); assertEquals(0, e.getStackTrace().length);
    assertEquals("OwnerSnapshotException", e.toString()); assertThrows(OwnerSnapshotException.class, f::read);
    assertThrows(OwnerSnapshotException.class, () -> new Fixture().publish(root(1, "d1", "old", "v1", "epoch", 10)));
  }
  @Test void unavailableProductionSpisAndDefaultStoreNeverActivate() {
    var d = new ApprovalOwnerSnapshotStore();
    assertThrows(OwnerSnapshotException.class, () -> d.publish(d.beginAuthentication(K), root(1, "d1")));
    assertThrows(OwnerSnapshotException.class, () -> new UnavailableAdmission().authenticate(null, null, null, null));
    assertThrows(OwnerSnapshotException.class, () -> new UnavailableClock().nowBounds());
    assertThrows(OwnerSnapshotException.class, () -> new UnavailableHighWatermark().load(K));
    assertThrows(OwnerSnapshotException.class, () -> new UnavailableHighWatermark().compareAndAdvance(K, null, null));
    d.close(); d.close(); assertThrows(OwnerSnapshotException.class, () -> d.beginAuthentication(K));
  }
  @Test void timeAtExpiryUnknownRollbackAndNotBeforeFailClosed() {
    Fixture f = new Fixture(); f.publish(root(1, "d1"));
    try (var a = f.read()) {
      f.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted");
      assertThrows(OwnerSnapshotException.class, a::finishRead);
      assertThrows(OwnerSnapshotException.class, a::finishRead);
    }
    assertThrows(OwnerSnapshotException.class, f::read);
    for (int scenario = 0; scenario < 4; scenario++) {
      Fixture x = new Fixture(); x.publish(root(1, "d1"));
      if (scenario == 0) x.failClock = true;
      if (scenario == 1) x.time = new Bounds(BASE, BASE.plusSeconds(1), 0, "trusted");
      if (scenario == 2) x.time = new Bounds(BASE.minusSeconds(1), BASE, 2, "trusted");
      if (scenario == 3) x.time = new Bounds(BASE, BASE.plusSeconds(1), 2, "unregistered");
      assertThrows(OwnerSnapshotException.class, x::read);
    }
    Fixture before = new Fixture(); before.time = new Bounds(BASE.minusSeconds(1), BASE, 1, "trusted");
    assertThrows(OwnerSnapshotException.class, () -> before.publish(root(1, "d1")));
    assertNull(before.mark);
  }
  @Test void expiredBaselineWithoutReadRequiresNewBootstrap() {
    Fixture f = new Fixture(); f.publish(root(1, "d1")); f.mode = AdmissionMode.CONTINUOUS;
    f.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted");
    long writes = f.calls.stream().filter("persist"::equals).count();
    Root renewal = root(1, "d1", "boot", "v1", "epoch", 20);
    assertThrows(OwnerSnapshotException.class, () -> f.publish(renewal));
    assertEquals(writes, f.calls.stream().filter("persist"::equals).count());
    assertThrows(OwnerSnapshotException.class, f::read);
    f.mode = AdmissionMode.BOOTSTRAP;
    f.publish(renewal);
    try (var read = f.read()) { read.finishRead(); }

    Fixture direct = new Fixture(); direct.publish(root(1, "d1"));
    direct.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted");
    assertThrows(OwnerSnapshotException.class, () -> direct.publish(renewal)); // close old cycle first
    assertEquals(1, direct.calls.stream().filter("persist"::equals).count());
    direct.publish(renewal); // a fresh authenticated bootstrap may now recover
    try (var read = direct.read()) { read.finishRead(); }
  }
  @Test void expiryDuringAuthenticationOrPersistenceCannotPublishContinuously() throws Exception {
    for (boolean pauseAdmission : new boolean[] {true, false}) {
      for (boolean nextGeneration : new boolean[] {false, true}) {
        Fixture f = new Fixture(); f.publish(root(1, "d1")); f.mode = AdmissionMode.CONTINUOUS;
        Root candidate = nextGeneration ? root(2, "d2", "boot", "v2", "epoch", 20)
            : root(1, "d1", "boot", "v1", "epoch", 20);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        if (pauseAdmission) { f.admissionEntered = entered; f.admissionRelease = release; }
        else { f.entered = entered; f.release = release; }
        var cycle = f.store.beginAuthentication(K);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (var oldRead = f.read()) {
          Future<?> work = executor.submit(() -> assertThrows(OwnerSnapshotException.class,
              () -> f.store.publish(cycle, candidate)));
          try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            f.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted");
            release.countDown(); work.get(10, TimeUnit.SECONDS);
            assertEquals(pauseAdmission ? 1 : 2, f.calls.stream().filter("persist"::equals).count());
            assertEquals(!pauseAdmission && nextGeneration ? 2 : 1, f.mark.generation());
            assertThrows(OwnerSnapshotException.class, oldRead::finishRead);
            assertThrows(OwnerSnapshotException.class, f::read);
            f.entered = null; f.admissionEntered = null;
            long writes = f.calls.stream().filter("persist"::equals).count();
            assertThrows(OwnerSnapshotException.class, () -> f.publish(candidate));
            assertEquals(writes, f.calls.stream().filter("persist"::equals).count());
            f.mode = AdmissionMode.BOOTSTRAP;
            f.publish(candidate); // bootstrap authenticates against the actual persisted mark
            try (var read = f.read()) {
              assertEquals(nextGeneration ? "v2" : "v1", ((SecretBinding) read.fact("ref").binding()).currentVersion());
              read.finishRead();
            }
          } finally { release.countDown(); }
        } finally {
          executor.shutdownNow(); assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS)); f.store.close();
        }
      }
    }
  }
  @Test void expiredOldReadCannotCloseRenewedRootOrNewCycle() {
    Fixture f = new Fixture(); f.publish(root(1, "d1")); f.mode = AdmissionMode.CONTINUOUS;
    try (var oldRead = f.read()) {
      f.publish(root(1, "d1", "boot", "v1", "epoch", 20));
      var newCycle = f.store.beginAuthentication(K);
      f.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted");
      assertThrows(OwnerSnapshotException.class, oldRead::finishRead);
      try (var current = f.read()) { current.finishRead(); }
      f.store.publish(newCycle, root(1, "d1", "boot", "v1", "epoch", 30));
      try (var current = f.read()) { current.finishRead(); }
    }
  }
  @Test void orderRenewalAndNewBootRecoveryNeedAuthenticatedBootstrap() {
    Fixture f = new Fixture(); f.publish(root(1, "d1")); f.mode = AdmissionMode.CONTINUOUS;
    try (var a = f.read()) {
      f.publish(root(1, "d1", "boot", "v1", "epoch", 20));
      a.finishRead(); // same facts, no fence
    }
    assertThrows(OwnerSnapshotException.class, () -> f.publish(root(1, "d1", "boot", "CHANGED", "epoch", 20)));
    assertThrows(OwnerSnapshotException.class, f::read);
    Fixture restored = new Fixture("newboot"); restored.mark = f.mark;
    assertThrows(OwnerSnapshotException.class, () -> restored.store.capture(K, 42, "scope", "source", "epoch", "instance", "newboot"));
    restored.mode = AdmissionMode.CONTINUOUS;
    assertThrows(OwnerSnapshotException.class, () -> restored.publish(root(1, "d1", "newboot", "v1", "epoch", 20)));
    restored.mode = AdmissionMode.BOOTSTRAP; restored.publish(root(1, "d1", "newboot", "v1", "epoch", 20));
    try (var a = restored.store.capture(K, 42, "scope", "source", "epoch", "instance", "newboot")) { a.finishRead(); }
    for (Root bad : List.of(root(1, "other"), root(3, "gap"), root(2, "d2", "boot", "v1", "otherEpoch", 20))) {
      Fixture x = new Fixture(); x.publish(root(1, "d1")); x.mode = AdmissionMode.CONTINUOUS;
      assertThrows(OwnerSnapshotException.class, () -> x.publish(bad)); assertThrows(OwnerSnapshotException.class, x::read);
    }
    Fixture old = new Fixture(); old.publish(root(2, "d2"));
    assertThrows(OwnerSnapshotException.class, () -> old.publish(root(1, "d1")));
    assertThrows(OwnerContractException.class, () -> root(Long.MIN_VALUE, "overflow"));
  }
  @Test void newBootRequiresBootstrapBeforeSameOrNextGeneration() {
    Fixture f = new Fixture("newboot");
    f.mark = new Mark("source", "epoch", 1, "d1", Map.of(42L, "scope"));
    f.mode = AdmissionMode.CONTINUOUS;
    Root same = root(1, "d1", "newboot", "v1", "epoch", 20);
    Root next = root(2, "d2", "newboot", "v2", "epoch", 20);
    assertThrows(OwnerSnapshotException.class, () -> f.publish(same));
    assertFalse(f.calls.contains("persist"));
    assertThrows(OwnerSnapshotException.class, () -> f.publish(next));
    assertFalse(f.calls.contains("persist"));
    assertEquals(1, f.mark.generation());
    assertThrows(OwnerSnapshotException.class,
        () -> f.store.capture(K, 42, "scope", "source", "epoch", "instance", "newboot"));

    f.mode = AdmissionMode.BOOTSTRAP;
    f.publish(next);
    try (var read = f.store.capture(K, 42, "scope", "source", "epoch", "instance", "newboot")) {
      assertEquals("v2", ((SecretBinding) read.fact("ref").binding()).currentVersion());
      read.finishRead();
    }
    f.mode = AdmissionMode.CONTINUOUS;
    Root third = new Root(K, "source", "epoch", 3, "d3", "d2", next.tenants(), Map.of(), next.lease());
    f.publish(third);
    f.publish(third); // same facts and digest: idempotent renewal remains allowed
    assertEquals(3, f.calls.stream().filter("persist"::equals).count());
    try (var read = f.store.capture(K, 42, "scope", "source", "epoch", "instance", "newboot")) {
      assertEquals("v2", ((SecretBinding) read.fact("ref").binding()).currentVersion());
      read.finishRead();
    }
  }
  @Test void bootstrapIsPerSlotAndRequiredAgainAfterClosing() {
    for (int cause = 0; cause < 4; cause++) {
      Fixture f = new Fixture(); f.publish(root(1, "d1")); f.mode = AdmissionMode.CONTINUOUS;
      if (cause == 0) f.store.fence(K);
      if (cause == 1) f.store.disconnected(K);
      if (cause == 2) {
        f.reject = true;
        assertThrows(OwnerSnapshotException.class, () -> f.publish(root(2, "d2")));
        f.reject = false;
      }
      if (cause == 3) {
        f.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted");
        assertThrows(OwnerSnapshotException.class, f::read);
      }
      long writes = f.calls.stream().filter("persist"::equals).count();
      assertThrows(OwnerSnapshotException.class, () -> f.publish(root(2, "d2", "boot", "v2", "epoch", 20)));
      assertEquals(writes, f.calls.stream().filter("persist"::equals).count());
      assertThrows(OwnerSnapshotException.class, f::read);
      f.mode = AdmissionMode.BOOTSTRAP;
      f.publish(root(2, "d2", "boot", "v2", "epoch", 20));
      try (var read = f.read()) { read.finishRead(); }
    }
    Fixture f = new Fixture(); f.publish(root(1, "d1")); f.mode = AdmissionMode.CONTINUOUS;
    Root other = new Root(Kind.OWNERSHIP, "source", "epoch", 2, "d2", "d1",
        Map.of(42L, new Scope("scope", Map.of())), Map.of(), root(1, "d1").lease());
    assertThrows(OwnerSnapshotException.class,
        () -> f.store.publish(f.store.beginAuthentication(Kind.OWNERSHIP), other));
    assertEquals(1, f.calls.stream().filter("persist"::equals).count());
    try (var read = f.read()) { read.finishRead(); }
  }
  @Test void persistenceFailureDiscardsOldGoodRootAndNoUnpersistedPublication() {
    Fixture f = new Fixture(); f.publish(root(1, "d1")); f.failPersistence = true;
    try (var a = f.read()) {
      assertThrows(OwnerSnapshotException.class, () -> f.publish(root(2, "d2")));
      assertEquals(1, f.mark.generation());
      assertThrows(OwnerSnapshotException.class, a::finishRead); assertThrows(OwnerSnapshotException.class, f::read);
    }
  }
  @Test void fenceAThenBRequiresWholeNewReadAndFinallyReleasesHandles() {
    Fixture f = new Fixture(); f.publish(root(1, "d1"));
    try (var a = f.read()) {
      Object witnessA = a.witness();
      f.store.fence(K); f.publish(root(2, "d2", "boot", "v2", "epoch", 20));
      assertThrows(OwnerSnapshotException.class, a::finishRead);
      try (var b = f.read()) {
        assertNotSame(witnessA, b.witness()); assertEquals("v2", ((SecretBinding)b.fact("ref").binding()).currentVersion()); b.finishRead();
      }
    }
    var reads = new ArrayList<ApprovalOwnerSnapshotStore.Read>();
    try {
      for (int i = 0; i < 32; i++) reads.add(f.read());
      assertThrows(OwnerSnapshotException.class, f::read);
      reads.get(0).close(); reads.get(0).close();
      try (var replacement = f.read()) { replacement.finishRead(); }
      assertThrows(OwnerSnapshotException.class, reads.get(0)::witness);
      assertThrows(OwnerSnapshotException.class, () -> reads.get(0).fact("ref"));
      assertThrows(OwnerSnapshotException.class, reads.get(0)::finishRead);
    } finally { reads.forEach(ApprovalOwnerSnapshotStore.Read::close); }
    try (var a = f.read()) { throwAndClose(a); }
    try (var a = f.read()) { a.finishRead(); }
  }
  static void throwAndClose(ApprovalOwnerSnapshotStore.Read a) {
    assertThrows(IllegalStateException.class, () -> { try (a) { throw new IllegalStateException(); } });
  }
  @Test void fenceOrCloseWhileAdmissionOrPersistencePausedCannotLateReopen() throws Exception {
    for (int stage = 0; stage < 3; stage++) {
      boolean close = stage == 1, pauseAdmission = stage == 2;
      Fixture f = new Fixture(); f.publish(root(1, "d1"));
      f.mode = AdmissionMode.CONTINUOUS;
      CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
      if (pauseAdmission) { f.admissionEntered = entered; f.admissionRelease = release; }
      else { f.entered = entered; f.release = release; }
      var cycle = f.store.beginAuthentication(K);
      ExecutorService executor = Executors.newSingleThreadExecutor();
      Future<?> work = executor.submit(() -> assertThrows(OwnerSnapshotException.class, () -> f.store.publish(cycle, root(2, "d2"))));
      try {
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        try (var a = f.read()) { assertEquals("v1", ((SecretBinding)a.fact("ref").binding()).currentVersion()); }
        if (close) f.store.close(); else f.store.fence(K);
        assertThrows(OwnerSnapshotException.class, f::read);
        var newerCycle = close ? null : f.store.beginAuthentication(K);
        release.countDown(); work.get(10, TimeUnit.SECONDS);
        assertEquals(pauseAdmission ? 1 : 2, f.calls.stream().filter("persist"::equals).count());
        assertThrows(OwnerSnapshotException.class, f::read);
        assertThrows(OwnerSnapshotException.class, () -> f.store.publish(cycle, root(2, "d2")));
        if (!close) {
          f.entered = null; f.admissionEntered = null;
          f.mode = AdmissionMode.BOOTSTRAP;
          f.store.publish(newerCycle, root(2, "d2")); // stale failure must not invalidate this cycle
          try (var a = f.read()) { a.finishRead(); }
          f.store.fence(K); f.mode = AdmissionMode.CONTINUOUS;
          long writes = f.calls.stream().filter("persist"::equals).count();
          assertThrows(OwnerSnapshotException.class, () -> f.publish(root(2, "d2")));
          assertEquals(writes, f.calls.stream().filter("persist"::equals).count());
          f.mode = AdmissionMode.BOOTSTRAP;
          f.publish(root(2, "d2"));
          try (var a = f.read()) { a.finishRead(); }
        }
      } finally { release.countDown(); executor.shutdownNow(); assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS)); }
    }
  }
  @Test void immutableInputBudgetsAndFixedOutputs() {
    var facts = new HashMap<String, Fact>(); facts.put("ref", new Fact("ref", secret("v1")));
    var tenants = new HashMap<Long, Scope>(); tenants.put(42L, new Scope("scope", facts));
    Root r = new Root(K, "source", "epoch", 1, "d1", null, tenants, Map.of(), root(1, "d1").lease());
    facts.clear(); tenants.clear();
    Fixture f = new Fixture(); f.publish(r);
    try (var a = f.read()) { assertNotNull(a.fact("ref")); a.finishRead(); }
    var many = new HashMap<String, Fact>(); for (int i=0; i<101; i++) many.put("r"+i, new Fact("r"+i, null));
    assertThrows(OwnerContractException.class, () -> new Scope("scope", many));
    var manyTenants = new HashMap<Long, Scope>(); for (long i=1; i<=65; i++) manyTenants.put(i, new Scope("scope", Map.of()));
    assertThrows(OwnerContractException.class, () -> new Root(K, "source", "epoch", 1, "d1", null, manyTenants, Map.of(), r.lease()));
    assertThrows(OwnerContractException.class, () -> new Root(Kind.OWNERSHIP, "source", "epoch", 1, "d1", null, r.tenants(), Map.of(), r.lease()));
    for (Object value : List.of(r, r.lease(), r.tenants().get(42L), r.tenants().get(42L).facts().get("ref"),
        K, f.time, f.mark, f.store, f.store.beginAuthentication(K), AdmissionMode.BOOTSTRAP)) {
      assertTrue(value.toString().matches("[A-Za-z]+"));
    }
    assertThrows(OwnerContractException.class, () -> new Root(K, "s".repeat(65), "epoch", 1, "d", null, r.tenants(), Map.of(), r.lease()));
    assertThrows(OwnerContractException.class, () -> new Fact("r".repeat(129), null));
    assertThrows(OwnerContractException.class, () -> new Scope("s".repeat(513), Map.of()));
  }
}
