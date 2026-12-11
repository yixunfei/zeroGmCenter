package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.config.ApprovalConfigDecoder;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.*;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate.*;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStoreTest.BASE;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalConfigPublicationGateTest {
  private record Slot(long tenant, boolean present, List<String> deleted) {}

  private static String target(String ref, long tenant, boolean invalid) {
    String host = tenant == 42 ? "example.invalid" : "other.example.invalid";
    return "      '" + ref + "':\n        tenantId: " + tenant + "\n        userId: 7\n"
        + "        targetRef: '" + ref + "'\n        channel: PRIVATE_WEBHOOK\n"
        + "        endpoint: 'https://" + host + "/hook?key=value'\n        allowedHost: '" + host + "'\n"
        + "        secretRef: 'secret-a'\n        secretVersion: 's1'\n        authMode: BEARER\n"
        + "        authProtocol: BEARER_V1\n        ownershipProofRef: 'proof-a'\n"
        + (invalid ? "" : "        ownershipProofVersion: 'p1'\n")
        + "        networkPolicyRef: 'network-a'\n        networkPolicyVersion: 'n1'\n";
  }

  private static byte[] payload(String revision) {
    String yaml = "schemaVersion: 1\ntenants:\n  '42':\n    enabled: true\n    revision: '" + revision
        + "'\n    targets:\n" + target("target-a", 42, false)
        + "  '43':\n    enabled: false\n    revision: 'disabled'\n    targets: {}\n"
        + "  '45':\n    enabled: true\n    revision: 'invalid'\n    targets:\n" + target("target-b", 45, true);
    List<Slot> slots = List.of(new Slot(42, true, List.of("deleted")), new Slot(43, true, List.of()),
        new Slot(44, false, List.of()), new Slot(45, true, List.of()));
    try {
      var bytes = new ByteArrayOutputStream();
      var out = new DataOutputStream(bytes);
      out.writeBytes("GMC1"); out.writeInt(slots.size());
      for (Slot slot : slots) {
        out.writeLong(slot.tenant()); write(out, "scope-" + slot.tenant()); out.writeByte(1);
        out.writeByte(slot.present() ? 1 : 0); out.writeInt(slot.deleted().size());
        for (String ref : slot.deleted()) write(out, ref);
      }
      write(out, yaml); out.flush();
      return bytes.toByteArray();
    } catch (IOException impossible) { throw new AssertionError(impossible); }
  }

  private static void write(DataOutputStream out, String value) throws IOException {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8); out.writeInt(bytes.length); out.write(bytes);
  }

  private static Root root(byte[] payload, long generation, String digest, int until) {
    Map<Long, Scope> scopes = new LinkedHashMap<>();
    ApprovalConfigDecoder.decode(payload).tenants().forEach((id, slot) ->
        scopes.put(id, new Scope(slot.scopeId(), Map.of(), slot.fact())));
    return new Root(Kind.CONFIG, "source", "epoch", generation, digest, generation == 1 ? null : "d1",
        scopes, Map.of(), new Lease("lease", "instance", "boot", "trusted", BASE, BASE.plusSeconds(until)),
        ConfigPayload.boundedCopy(payload));
  }

  private static Registration registration(ApprovalOwnerSnapshotStore store, long tenant) {
    return new Registration(store, tenant, "scope-" + tenant, "source", "epoch", "instance", "boot");
  }

  private static ApprovalConfigPublicationGate gate(ApprovalOwnerSnapshotStore store, long... tenants) {
    List<Registration> entries = new ArrayList<>();
    for (long tenant : tenants) entries.add(registration(store, tenant));
    return new ApprovalConfigPublicationGate(entries);
  }

  private static ConfigRead open(ApprovalConfigPublicationGate gate, long tenant) {
    return assertInstanceOf(ConfigRead.class, gate.open(tenant));
  }

  private static void unavailable(OpenResult result) {
    var value = assertInstanceOf(Unavailable.class, result);
    assertEquals("CONFIG_UNAVAILABLE", value.code()); assertEquals("Unavailable", value.toString());
  }

  private static void failure(Runnable action) {
    var error = assertThrows(ConfigReadException.class, action::run);
    assertEquals("CONFIG_UNAVAILABLE", error.code()); assertEquals("CONFIG_UNAVAILABLE", error.getMessage());
    assertEquals("ConfigReadException", error.toString()); assertNull(error.getCause());
    assertEquals(0, error.getStackTrace().length); assertEquals(0, error.getSuppressed().length);
    error.addSuppressed(new RuntimeException("private"));
    assertEquals(0, error.getSuppressed().length);
  }

  @Test void completeFactsAndSourceAreFromOneReadAndImmutable() {
    var fixture = new ApprovalConfigStoreTest.Fixture();
    try (var store = fixture.store) {
      byte[] data = payload("rev-1"); Root root = root(data, 1, "d1", 10); fixture.publish(root);
      var gate = gate(store, 42, 43, 44, 45);
      assertEquals("ApprovalConfigPublicationGate", gate.toString());
      for (long tenant : new long[] {42, 43, 44, 45}) {
        try (var read = open(gate, tenant)) {
          assertEquals("ConfigRead", read.toString());
          ConfigView view = read.view(); ConfigSource source = view.source();
          assertEquals(Kind.CONFIG, source.kind()); assertEquals(tenant, source.tenantId());
          assertEquals("scope-" + tenant, source.scopeId()); assertEquals("source", source.sourceId());
          assertEquals("epoch", source.epoch()); assertEquals(1, source.semanticGeneration());
          assertEquals("d1", source.digest()); assertEquals("ConfigSource", source.toString());
          TenantFact expected = root.tenants().get(tenant).configFact();
          if (tenant == 42 || tenant == 43) {
            var present = assertInstanceOf(PresentView.class, view);
            var binding = present.binding();
            assertSame(((Present) expected).binding(), binding); // shared frozen value, not a new per-target map
            assertEquals("PresentView", present.toString());
            if (tenant == 42) {
              assertTrue(binding.enabled()); assertEquals(Set.of("deleted"), binding.tombstones());
              assertEquals("https://example.invalid/hook?key=value", binding.candidates().get("target-a").canonicalEndpoint());
              assertThrows(UnsupportedOperationException.class, () -> binding.candidates().clear());
              assertThrows(UnsupportedOperationException.class, () -> binding.tombstones().clear());
            } else assertFalse(binding.enabled());
          } else if (tenant == 44) {
            assertInstanceOf(Absent.class, expected);
            assertEquals("NotConfiguredView", assertInstanceOf(NotConfiguredView.class, view).toString());
          } else {
            var invalid = assertInstanceOf(InvalidView.class, view);
            assertEquals(((Invalid) expected).code(), invalid.code());
            assertEquals(((Invalid) expected).partials(), invalid.partials());
            assertFalse(invalid.partials().isEmpty());
            assertTrue(invalid.partials().get("target-b").ownershipProofVersion().isEmpty());
            assertThrows(UnsupportedOperationException.class, () -> invalid.partials().clear());
            assertEquals("InvalidView", invalid.toString());
          }
          read.finishRead();
        }
      }
      Arrays.fill(data, (byte) 0); // the published immutable values do not retain this external byte array
      try (var read = open(gate, 42)) {
        assertEquals(Set.of("deleted"), ((PresentView) read.view()).binding().tombstones()); read.finishRead();
      }
    }
  }

  @Test void registrationIsBoundedValidatedFrozenAndDefaultIsUnavailable() {
    var fixture = new ApprovalConfigStoreTest.Fixture();
    try (var store = fixture.store) {
      fixture.publish(root(payload("rev-1"), 1, "d1", 10));
      var defaults = new ApprovalConfigPublicationGate();
      unavailable(defaults.open(42)); unavailable(defaults.open(0)); unavailable(defaults.open(-1));
      List<Registration> entries = new ArrayList<>();
      for (long id = 1; id <= 64; id++) entries.add(registration(store, id));
      var gate = new ApprovalConfigPublicationGate(entries);
      entries.clear();
      try (var read = open(gate, 42)) { read.view(); read.finishRead(); }
      unavailable(gate.open(65)); unavailable(gate.open(1)); // registered tenant without a root slot
      for (long id = 1; id <= 65; id++) entries.add(registration(store, id));
      assertThrows(OwnerContractException.class, () -> new ApprovalConfigPublicationGate(entries));
      assertThrows(OwnerContractException.class, () -> new ApprovalConfigPublicationGate(
          List.of(registration(store, 42), registration(store, 42))));
      assertThrows(OwnerContractException.class, () -> new ApprovalConfigPublicationGate(null));
      assertThrows(OwnerContractException.class, () -> new ApprovalConfigPublicationGate(Arrays.asList((Registration) null)));
      assertThrows(OwnerContractException.class, () -> registration(null, 42));
      assertThrows(OwnerContractException.class, () -> registration(store, 0));
      assertThrows(OwnerContractException.class, () -> new Registration(store, 42, "bad scope", "source", "epoch", "instance", "boot"));
      assertThrows(OwnerContractException.class, () -> new Registration(store, 42, "scope", "s".repeat(65), "epoch", "instance", "boot"));
      assertThrows(OwnerContractException.class, () -> new Registration(store, 42, "scope", "source", "", "instance", "boot"));
      assertThrows(OwnerContractException.class, () -> new Registration(store, 42, "scope", "source", "epoch", null, "boot"));
      assertThrows(OwnerContractException.class, () -> new Registration(store, 42, "scope", "source", "epoch", "instance", " "));
      assertEquals("Registration", registration(store, 42).toString());
      assertFalse(Modifier.isPublic(Registration.class.getModifiers()));
      assertTrue(Modifier.isFinal(ApprovalConfigPublicationGate.class.getModifiers()));
      assertEquals(1, ApprovalConfigPublicationGate.class.getConstructors().length);
      for (Class<?> type : List.of(ConfigRead.class, Unavailable.class, PresentView.class,
          NotConfiguredView.class, InvalidView.class)) assertEquals(0, type.getConstructors().length);
      assertEquals(0, ConfigReadException.class.getConstructors().length);
      assertThrows(OwnerContractException.class, () -> new ConfigSource(Kind.SECRET, 42, "scope", "source", "epoch", 1, "d1"));
    }
  }

  @Test void captureRejectsEachWrongTupleAndUnavailableStore() {
    var fixture = new ApprovalConfigStoreTest.Fixture();
    try (var store = fixture.store) {
      fixture.publish(root(payload("rev-1"), 1, "d1", 10));
      List<Registration> wrong = List.of(
          new Registration(store, 42, "wrong", "source", "epoch", "instance", "boot"),
          new Registration(store, 42, "scope-42", "wrong", "epoch", "instance", "boot"),
          new Registration(store, 42, "scope-42", "source", "wrong", "instance", "boot"),
          new Registration(store, 42, "scope-42", "source", "epoch", "wrong", "boot"),
          new Registration(store, 42, "scope-42", "source", "epoch", "instance", "wrong"));
      for (var item : wrong) unavailable(new ApprovalConfigPublicationGate(List.of(item)).open(42));
      var gate = gate(store, 42, 46);
      unavailable(gate.open(46)); unavailable(gate.open(Long.MIN_VALUE)); unavailable(gate.open(47));
      try (var read = open(gate, 42)) { read.view(); read.finishRead(); }
      store.close(); unavailable(gate.open(42));
      unavailable(gate(new ApprovalOwnerSnapshotStore(), 42).open(42));
    }
  }

  @Test void lifecycleMisuseIsTerminalAndSuccessfulFinishAndCloseAreIdempotent() {
    var fixture = new ApprovalConfigStoreTest.Fixture();
    try (var store = fixture.store) {
      fixture.publish(root(payload("rev-1"), 1, "d1", 10)); var gate = gate(store, 42);
      try (var read = open(gate, 42)) {
        failure(read::finishRead); failure(read::view); failure(read::finishRead);
      }
      try (var read = open(gate, 42)) {
        read.view(); failure(read::view); failure(read::finishRead);
      }
      var finished = open(gate, 42);
      finished.view(); finished.finishRead(); finished.finishRead();
      store.fence(Kind.CONFIG); finished.finishRead(); // success is terminal despite a later fence
      failure(finished::view); failure(finished::finishRead); // misuse cannot be repaired by retry
      finished.close(); finished.close(); failure(finished::view); failure(finished::finishRead);
    }
  }

  @Test void fenceDisconnectAndNewSemanticsInvalidateStagedRead() {
    for (int scenario = 0; scenario < 3; scenario++) {
      var fixture = new ApprovalConfigStoreTest.Fixture();
      try (var store = fixture.store) {
        fixture.publish(root(payload("rev-1"), 1, "d1", 10));
        var gate = gate(store, 42);
        try (var old = open(gate, 42)) {
          old.view();
          if (scenario == 0) store.fence(Kind.CONFIG);
          if (scenario == 1) store.disconnected(Kind.CONFIG);
          if (scenario == 2) {
            fixture.mode = AdmissionMode.CONTINUOUS;
            fixture.publish(root(payload("rev-2"), 2, "d2", 20));
          }
          failure(old::finishRead); failure(old::finishRead); failure(old::view);
        }
        if (scenario < 2) unavailable(gate.open(42));
        else try (var fresh = open(gate, 42)) {
          assertEquals(2, fresh.view().source().semanticGeneration()); fresh.finishRead();
        }
      }
    }
  }

  @Test void sameFactsRenewalDoesNotExtendOldLeaseOrInvalidateTheNewRoot() {
    var fixture = new ApprovalConfigStoreTest.Fixture();
    try (var store = fixture.store) {
      byte[] data = payload("rev-1"); fixture.publish(root(data, 1, "d1", 10));
      var gate = gate(store, 42); fixture.mode = AdmissionMode.CONTINUOUS;
      try (var early = open(gate, 42); var expires = open(gate, 42)) {
        ConfigView earlier = early.view(); expires.view(); fixture.publish(root(data, 1, "d1", 20));
        early.finishRead();
        fixture.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted");
        failure(expires::finishRead); failure(expires::finishRead);
        try (var fresh = open(gate, 42)) {
          assertEquals(earlier.source(), fresh.view().source()); fresh.finishRead();
        }
      }
    }
  }

  @Test void sharedThirtyTwoHandleBudgetAndFailedReadRelease() {
    var fixture = new ApprovalConfigStoreTest.Fixture();
    try (var store = fixture.store) {
      fixture.publish(root(payload("rev-1"), 1, "d1", 10));
      store.publish(store.beginAuthentication(Kind.SECRET), ApprovalOwnerSnapshotStoreTest.root(1, "d1"));
      var gate = gate(store, 42); var config = new ArrayList<ConfigRead>();
      var others = new ArrayList<ApprovalOwnerSnapshotStore.Read>();
      try {
        for (int i = 0; i < 16; i++) {
          config.add(open(gate, 42));
          others.add(store.capture(Kind.SECRET, 42, "scope", "source", "epoch", "instance", "boot"));
        }
        unavailable(gate.open(42));
        failure(config.get(0)::finishRead); // failed phase still owns the slot until close
        unavailable(gate.open(42));
        config.get(0).close(); config.get(0).close();
        try (var replacement = open(gate, 42)) { replacement.view(); replacement.finishRead(); }
        try (var replacement = open(gate, 42)) { replacement.view(); replacement.finishRead(); }
      } finally {
        config.forEach(ConfigRead::close); others.forEach(ApprovalOwnerSnapshotStore.Read::close);
      }
    }
  }

  @Test void concurrentViewAndFinishCloseHaveOneOwnerAndRelease() throws Exception {
    var fixture = new ApprovalConfigStoreTest.Fixture();
    try (var store = fixture.store) {
      fixture.publish(root(payload("rev-1"), 1, "d1", 10)); var gate = gate(store, 42);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        try (var read = open(gate, 42)) {
          CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
          var action = (java.util.concurrent.Callable<Boolean>) () -> {
            ready.countDown(); assertTrue(start.await(10, TimeUnit.SECONDS));
            try { read.view(); return true; } catch (ConfigReadException ignored) { return false; }
          };
          Future<Boolean> one = pool.submit(action), two = pool.submit(action);
          try {
            assertTrue(ready.await(10, TimeUnit.SECONDS)); start.countDown();
            assertNotEquals(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
            failure(read::finishRead);
          } finally { start.countDown(); }
        }
        var read = open(gate, 42); read.view();
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        Future<?> finish = pool.submit(() -> {
          ready.countDown();
          try { assertTrue(start.await(10, TimeUnit.SECONDS));
            try { read.finishRead(); } catch (ConfigReadException expectedWhenClosedFirst) { /* legal race */ }
          } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
        });
        Future<?> close = pool.submit(() -> {
          ready.countDown();
          try { assertTrue(start.await(10, TimeUnit.SECONDS)); read.close(); }
          catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
        });
        try {
          assertTrue(ready.await(10, TimeUnit.SECONDS)); start.countDown();
          finish.get(10, TimeUnit.SECONDS); close.get(10, TimeUnit.SECONDS);
          failure(read::view); failure(read::finishRead); read.close();
        } finally { start.countDown(); read.close(); }
        try (var next = open(gate, 42)) { next.view(); next.finishRead(); }
      } finally {
        pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
      }
    }
  }
}
