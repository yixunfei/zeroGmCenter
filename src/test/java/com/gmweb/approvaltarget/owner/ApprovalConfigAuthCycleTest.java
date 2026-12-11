package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.config.ApprovalConfigDecoder;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStoreTest.BASE;
import static org.junit.jupiter.api.Assertions.*;

/** Local test doubles only; none authenticates an actual source or provides durable authority. */
class ApprovalConfigAuthCycleTest {
  private record Publication(Root root, ConfigProof proof) {}

  private static Publication publication(int until) throws IOException {
    var bytes = new ByteArrayOutputStream();
    var out = new DataOutputStream(bytes);
    out.writeBytes("GMC1"); out.writeInt(1); out.writeLong(42);
    write(out, "scope-42"); out.writeByte(1); out.writeByte(0); out.writeInt(0);
    write(out, "schemaVersion: 1\ntenants: {}\n"); out.flush();
    byte[] payload = bytes.toByteArray();
    var input = ConfigInput.boundedCopy(payload, new byte[] {7});
    var decoded = ApprovalConfigDecoder.decode(payload).tenants().get(42L);
    var root = new Root(CONFIG, "source", "epoch", 1, "d1", null,
        Map.of(42L, new Scope(decoded.scopeId(), Map.of(), decoded.fact())), Map.of(),
        new Lease("lease", "instance", "boot", "trusted", BASE, BASE.plusSeconds(until)), input.payload());
    return new Publication(root, input.proof());
  }

  private static void write(DataOutputStream out, String value) throws IOException {
    byte[] encoded = value.getBytes(StandardCharsets.UTF_8); out.writeInt(encoded.length); out.write(encoded);
  }
  private static void publish(ApprovalOwnerSnapshotStore store, Challenge cycle, Publication p) {
    store.publishConfig(cycle, p.root(), p.proof());
  }
  private static ApprovalOwnerSnapshotStore.Read read(ApprovalOwnerSnapshotStore store) {
    return store.capture(CONFIG, 42, "scope-42", "source", "epoch", "instance", "boot");
  }
  private static void assertReadable(ApprovalOwnerSnapshotStore store) {
    try (var read = read(store)) { assertNotNull(read.configValues()); read.finishRead(); }
  }
  private static void unavailable(Runnable action) {
    var error = assertThrows(OwnerSnapshotException.class, action::run);
    assertEquals("OWNER_UNAVAILABLE", error.getMessage());
    assertEquals("OwnerSnapshotException", error.toString());
    assertNull(error.getCause()); assertEquals(0, error.getStackTrace().length);
  }
  private static void validNonce(Challenge cycle) {
    String nonce = cycle.nonce();
    assertTrue(nonce.matches("[A-Za-z0-9_-]{43}"));
    byte[] decoded = Base64.getUrlDecoder().decode(nonce);
    assertEquals(32, decoded.length);
    assertEquals(nonce, Base64.getUrlEncoder().withoutPadding().encodeToString(decoded));
    Arrays.fill(decoded, (byte) 0);
    assertEquals(nonce, cycle.nonce());
    assertEquals("OwnerAuthenticationCycle", cycle.toString());
    assertFalse(cycle.toString().contains(nonce));
  }

  /** Reuses the accepted CONFIG fixture's test-only authority with an isolated store. */
  private static final class Harness implements AutoCloseable {
    final ApprovalConfigStoreTest.Fixture authority = new ApprovalConfigStoreTest.Fixture();
    final AtomicInteger clockCalls = new AtomicInteger();
    final ApprovalOwnerSnapshotStore store;
    Harness(Consumer<byte[]> random) {
      store = new ApprovalOwnerSnapshotStore("instance", "boot", authority, authority,
          () -> { clockCalls.incrementAndGet(); return authority.nowBounds(); }, authority, authority, random);
    }
    @Override public void close() { store.close(); authority.store.close(); }
  }

  @Test void bootstrapAndActiveSameFactsRenewalHaveImmutableEncodedNonces() throws Exception {
    var fixture = new ApprovalConfigStoreTest.Fixture();
    try (var store = fixture.store) {
      var first = store.beginAuthentication(CONFIG);
      validNonce(first); assertEquals(CONFIG, first.kind());
      assertTrue(Arrays.stream(Challenge.class.getDeclaredConstructors())
          .allMatch(constructor -> Modifier.isPrivate(constructor.getModifiers())));
      assertEquals("instance", first.instanceId()); assertEquals("boot", first.bootNonce());
      publish(store, first, publication(10)); assertReadable(store);
      fixture.mode = AdmissionMode.CONTINUOUS;
      var renewal = store.beginAuthentication(CONFIG);
      validNonce(renewal); publish(store, renewal, publication(20));
      assertReadable(store);
      unavailable(() -> publish(store, first, publicationUnchecked(10)));
      unavailable(() -> publish(store, renewal, publicationUnchecked(20)));
      assertReadable(store);
    }
  }

  private static Publication publicationUnchecked(int until) {
    try { return publication(until); } catch (IOException e) { throw new AssertionError(e); }
  }

  @Test void equalNoncesNeverReplaceObjectIdentityAndStaleAbortsAreNoOps() throws Exception {
    AtomicReference<byte[]> supplied = new AtomicReference<>();
    Consumer<byte[]> fixed = bytes -> { Arrays.fill(bytes, (byte) 42); supplied.set(bytes); };
    try (var a = new Harness(fixed); var b = new Harness(fixed)) {
      var first = a.store.beginAuthentication(CONFIG);
      String original = first.nonce(); Arrays.fill(supplied.get(), (byte) 0);
      assertEquals(original, first.nonce()); validNonce(first);
      publish(a.store, first, publication(10));
      a.authority.mode = AdmissionMode.CONTINUOUS;
      var replaced = a.store.beginAuthentication(CONFIG);
      var current = a.store.beginAuthentication(CONFIG);
      var foreign = b.store.beginAuthentication(CONFIG);
      assertEquals(replaced.nonce(), current.nonce()); assertEquals(current.nonce(), foreign.nonce());
      a.store.abortAuthentication(null); a.store.abortAuthentication(first);
      a.store.abortAuthentication(replaced); a.store.abortAuthentication(foreign);
      unavailable(() -> publish(a.store, first, publicationUnchecked(10)));
      unavailable(() -> publish(a.store, replaced, publicationUnchecked(20)));
      unavailable(() -> publish(a.store, foreign, publicationUnchecked(20)));
      assertReadable(a.store);
      publish(a.store, current, publication(20));
      a.store.abortAuthentication(current); a.store.abortAuthentication(replaced);
      assertReadable(a.store);
    }
  }

  @Test void currentAbortInvalidatesRootAndInFlightReadWithoutExternalCalls() throws Exception {
    try (var h = new Harness(bytes -> Arrays.fill(bytes, (byte) 4))) {
      publish(h.store, h.store.beginAuthentication(CONFIG), publication(10));
      try (var inFlight = read(h.store)) {
        assertNotNull(inFlight.configValues());
        var cycle = h.store.beginAuthentication(CONFIG);
        int clock = h.clockCalls.get(), auth = h.authority.authCalls, cas = h.authority.casCalls;
        h.store.abortAuthentication(cycle);
        assertEquals(clock, h.clockCalls.get()); assertEquals(auth, h.authority.authCalls);
        assertEquals(cas, h.authority.casCalls);
        unavailable(inFlight::finishRead); unavailable(() -> read(h.store));
        unavailable(() -> publish(h.store, cycle, publicationUnchecked(20)));
      }
    }
  }

  @Test void staleAbortWhileCasIsPendingPreservesNewCycleAndInstalledRoot() throws Exception {
    try (var h = new Harness(bytes -> Arrays.fill(bytes, (byte) 5))) {
      publish(h.store, h.store.beginAuthentication(CONFIG), publication(10));
      h.authority.mode = AdmissionMode.CONTINUOUS;
      var old = h.store.beginAuthentication(CONFIG);
      h.authority.entered = new CountDownLatch(1); h.authority.release = new CountDownLatch(1);
      ExecutorService pool = Executors.newSingleThreadExecutor();
      try {
        Future<?> pending = pool.submit(() -> unavailable(() -> publish(h.store, old, publicationUnchecked(20))));
        assertTrue(h.authority.entered.await(10, TimeUnit.SECONDS));
        var newer = h.store.beginAuthentication(CONFIG);
        h.store.abortAuthentication(old); assertReadable(h.store);
        h.authority.release.countDown(); pending.get(10, TimeUnit.SECONDS);
        h.authority.entered = null; h.authority.release = null;
        publish(h.store, newer, publication(20));
        h.store.abortAuthentication(old); assertReadable(h.store);
      } finally {
        if (h.authority.release != null) h.authority.release.countDown();
        pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
      }
    }
  }

  @Test void currentAbortDuringCasCannotReviveRoot() throws Exception {
    try (var h = new Harness(bytes -> Arrays.fill(bytes, (byte) 6))) {
      publish(h.store, h.store.beginAuthentication(CONFIG), publication(10));
      h.authority.mode = AdmissionMode.CONTINUOUS;
      var cycle = h.store.beginAuthentication(CONFIG);
      h.authority.entered = new CountDownLatch(1); h.authority.release = new CountDownLatch(1);
      ExecutorService pool = Executors.newSingleThreadExecutor();
      try (var inFlight = read(h.store)) {
        Future<?> pending = pool.submit(() -> unavailable(() -> publish(h.store, cycle, publicationUnchecked(20))));
        assertTrue(h.authority.entered.await(10, TimeUnit.SECONDS));
        h.store.abortAuthentication(cycle);
        unavailable(inFlight::finishRead); unavailable(() -> read(h.store));
        h.authority.release.countDown(); pending.get(10, TimeUnit.SECONDS);
        unavailable(() -> read(h.store));
        unavailable(() -> publish(h.store, cycle, publicationUnchecked(20)));
      } finally {
        h.authority.release.countDown(); pool.shutdownNow();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
      }
    }
  }

  @Test void randomFailureClosesOnlyAffectedKindAndInvalidatesOldCycle() throws Exception {
    AtomicBoolean fail = new AtomicBoolean();
    try (var h = new Harness(bytes -> {
      if (fail.get()) throw new IllegalStateException("PRIVATE-RANDOM-SOURCE");
      Arrays.fill(bytes, (byte) 7);
    })) {
      publish(h.store, h.store.beginAuthentication(CONFIG), publication(10));
      h.store.publish(h.store.beginAuthentication(SECRET), ApprovalOwnerSnapshotStoreTest.root(1, "d1"));
      try (var configRead = read(h.store)) {
        var old = h.store.beginAuthentication(CONFIG);
        int clock = h.clockCalls.get(), auth = h.authority.authCalls, cas = h.authority.casCalls;
        fail.set(true);
        unavailable(() -> h.store.beginAuthentication(CONFIG));
        assertEquals(clock, h.clockCalls.get()); assertEquals(auth, h.authority.authCalls);
        assertEquals(cas, h.authority.casCalls);
        unavailable(configRead::finishRead); unavailable(() -> read(h.store));
        unavailable(() -> publish(h.store, old, publicationUnchecked(20)));
        try (var secret = h.store.capture(SECRET, 42, "scope", "source", "epoch", "instance", "boot")) {
          assertNotNull(secret.fact("ref")); secret.finishRead();
        }
      }
    }
  }

  @Test void fenceAndClosePreemptBlockedGenerationAndLateFailureCannotCloseNewRoot() throws Exception {
    for (boolean close : new boolean[] {false, true}) {
      var pause = new AtomicBoolean();
      var entered = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      try (var h = new Harness(bytes -> {
        if (pause.compareAndSet(true, false)) {
          entered.countDown();
          try {
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException();
          } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(); }
          throw new IllegalStateException("LATE-RANDOM-FAILURE");
        }
        Arrays.fill(bytes, (byte) 8);
      })) {
        publish(h.store, h.store.beginAuthentication(CONFIG), publication(10));
        pause.set(true);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
          Future<?> pending = pool.submit(() -> unavailable(() -> h.store.beginAuthentication(CONFIG)));
          assertTrue(entered.await(10, TimeUnit.SECONDS));
          Future<?> barrier = pool.submit(() -> { if (close) h.store.close(); else h.store.fence(CONFIG); });
          barrier.get(5, TimeUnit.SECONDS);
          unavailable(() -> read(h.store));
          if (!close) {
            publish(h.store, h.store.beginAuthentication(CONFIG), publication(20));
            assertReadable(h.store);
          }
          release.countDown(); pending.get(10, TimeUnit.SECONDS);
          if (close) unavailable(() -> read(h.store)); else assertReadable(h.store);
        } finally {
          release.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
      }
    }
  }
}
