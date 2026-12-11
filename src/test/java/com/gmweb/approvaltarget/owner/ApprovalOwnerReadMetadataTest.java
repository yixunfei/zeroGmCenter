package com.gmweb.approvaltarget.owner;

import org.junit.jupiter.api.Test;
import java.lang.reflect.Modifier;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStoreTest.*;

class ApprovalOwnerReadMetadataTest {
  private static ApprovalOwnerSnapshotStore.ReadMetadata copy(Root root, long tenant) {
    Fixture f = new Fixture();
    f.store.publish(f.store.beginAuthentication(root.kind()), root);
    try (var read = f.store.capture(root.kind(), tenant, root.tenants().get(tenant).scopeId(),
        root.sourceId(), root.epoch(), "instance", "boot")) {
      var value = read.metadata(); read.finishRead(); return value;
    }
  }
  private static Root variant(Kind kind, long tenant, String scope, String source, String epoch,
      long generation, String digest) {
    return new Root(kind, source, epoch, generation, digest, null,
        Map.of(tenant, new Scope(scope, Map.of())), Map.of(), root(1, "d1").lease());
  }
  @Test void sameReadAndMaximumLegalValuesAndCaptureBinding() {
    Fixture f = new Fixture(); f.publish(root(1, "d1"));
    try (var read = f.read()) {
      var value = read.metadata();
      assertEquals(42, value.tenantId()); assertEquals("scope", value.scopeId());
      assertEquals("source", value.sourceId()); assertEquals("epoch", value.epoch());
      assertEquals(K, value.kind()); assertEquals(1, value.semanticGeneration()); assertEquals("d1", value.digest());
      assertEquals(42, ((ApprovalOwnerValues.SecretBinding) read.fact("ref").binding()).tenantId());
      read.finishRead();
    }
    assertThrows(OwnerSnapshotException.class, () -> f.store.capture(K, 43, "scope", "source", "epoch", "instance", "boot"));
    assertThrows(OwnerSnapshotException.class, () -> f.store.capture(K, 42, "wrong", "source", "epoch", "instance", "boot"));
    assertThrows(OwnerSnapshotException.class, () -> f.store.capture(K, 42, "scope", "wrong", "epoch", "instance", "boot"));
    String v = "x".repeat(64), scope = "s".repeat(512);
    var max = copy(variant(Kind.OWNERSHIP, Long.MAX_VALUE, scope, v, v, Long.MAX_VALUE, v), Long.MAX_VALUE);
    assertEquals(Long.MAX_VALUE, max.tenantId()); assertEquals(Long.MAX_VALUE, max.semanticGeneration());
    assertEquals(scope, max.scopeId()); assertEquals(v, max.sourceId()); assertEquals(v, max.epoch()); assertEquals(v, max.digest());
  }
  @Test void renewalKeepsFixedSemanticValueAndOriginalLease() {
    Fixture f = new Fixture(); f.publish(root(1, "d1")); f.mode = AdmissionMode.CONTINUOUS;
    try (var a = f.read()) {
      var before = a.metadata();
      f.publish(root(1, "d1", "boot", "v1", "epoch", 20));
      try (var b = f.read()) {
        assertEquals(before, a.metadata()); assertEquals(before, b.metadata());
        assertEquals(before.hashCode(), b.metadata().hashCode());
        assertEquals(a.fact("ref"), b.fact("ref")); a.finishRead(); b.finishRead();
      }
    }
    Fixture expiring = new Fixture(); expiring.publish(root(1, "d1")); expiring.mode = AdmissionMode.CONTINUOUS;
    try (var a = expiring.read()) {
      var copied = a.metadata(); expiring.publish(root(1, "d1", "boot", "v1", "epoch", 20));
      expiring.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted");
      assertThrows(OwnerSnapshotException.class, a::finishRead);
      assertThrows(OwnerSnapshotException.class, a::metadata);
      try (var b = expiring.read()) { assertEquals(copied, b.metadata()); b.finishRead(); }
    }
  }
  @Test void fenceCloseAndFailureCannotProduceFinishedResult() {
    for (int scenario = 0; scenario < 3; scenario++) {
      Fixture f = new Fixture(); f.publish(root(1, "d1"));
      var read = f.read(); var copied = read.metadata(); assertNotNull(copied);
      if (scenario == 0) f.store.fence(K);
      if (scenario == 1) f.store.close();
      if (scenario == 2) read.close();
      var e = assertThrows(OwnerSnapshotException.class, read::finishRead);
      assertEquals("OWNER_UNAVAILABLE", e.getMessage()); assertNull(e.getCause());
      assertFalse(e.toString().contains("SECRET-SENTINEL"));
      assertThrows(OwnerSnapshotException.class, read::metadata);
      read.close(); read.close();
    }
    Fixture f = new Fixture(); f.publish(root(1, "d1"));
    var read = f.read(); read.metadata(); read.finishRead(); f.store.fence(K);
    read.finishRead(); assertNotNull(read.metadata()); read.close(); read.close();
    assertThrows(OwnerSnapshotException.class, read::metadata);
  }
  @Test void allFieldsParticipateAndValueContainsNoHandles() {
    var base = copy(variant(Kind.OWNERSHIP, 42, "scope", "source", "epoch", 1, "digest"), 42);
    assertEquals(base, copy(variant(Kind.OWNERSHIP, 42, "scope", "source", "epoch", 1, "digest"), 42));
    for (Root different : List.of(variant(Kind.SECRET, 42, "scope", "source", "epoch", 1, "digest"),
        variant(Kind.OWNERSHIP, 43, "scope", "source", "epoch", 1, "digest"),
        variant(Kind.OWNERSHIP, 42, "other", "source", "epoch", 1, "digest"),
        variant(Kind.OWNERSHIP, 42, "scope", "other", "epoch", 1, "digest"),
        variant(Kind.OWNERSHIP, 42, "scope", "source", "other", 1, "digest"),
        variant(Kind.OWNERSHIP, 42, "scope", "source", "epoch", 2, "digest"),
        variant(Kind.OWNERSHIP, 42, "scope", "source", "epoch", 1, "other"))) {
      assertNotEquals(base, copy(different, different.tenants().keySet().iterator().next()));
    }
    assertEquals("OwnerReadMetadata", base.toString());
    assertTrue(Arrays.stream(base.getClass().getDeclaredConstructors()).allMatch(c -> Modifier.isPrivate(c.getModifiers())));
    assertTrue(Arrays.stream(base.getClass().getDeclaredFields()).allMatch(f -> Modifier.isFinal(f.getModifiers())
        && (f.getType() == long.class || f.getType() == String.class || f.getType() == Kind.class)));
  }
}
