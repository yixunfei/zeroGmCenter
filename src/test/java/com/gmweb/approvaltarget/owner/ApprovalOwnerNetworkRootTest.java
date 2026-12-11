package com.gmweb.approvaltarget.owner;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStore.NetworkReadCopy.Presence.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStoreTest.BASE;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStoreTest.Fixture;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerValues.*;

class ApprovalOwnerNetworkRootTest {
  private static final Kind NETWORK = Kind.NETWORK;

  private static Lease lease(String id, int until) {
    return new Lease(id, "instance", "boot", "trusted", BASE, BASE.plusSeconds(until));
  }

  private static Root root(Map<Long, Scope> tenants, Map<String, AddressTable> tables) {
    return new Root(NETWORK, "source", "epoch", 1, "d1", null, tenants, tables, lease("lease", 10));
  }

  private static AddressTable table(String version, int address, AddressClass classification) {
    return new AddressTable(version, new byte[] {1}, List.of(entry(address, 8, classification)));
  }

  private static AddressEntry entry(int address, int bits, AddressClass classification) {
    return new AddressEntry(new Cidr(new byte[] {(byte) address, 0, 0, 0}, bits), classification);
  }

  private static NetworkBinding binding(long tenant, String ref, String tableRef, String version, byte digest) {
    return new NetworkBinding(new NetworkRequest(tenant, "notify.example.invalid", 443, ref, "v"),
        List.of(), tableRef, version, new byte[] {digest}, NetworkState.APPROVED);
  }

  private static Fact fact(long tenant, String ref, String tableRef, String version) {
    return new Fact(ref, binding(tenant, ref, tableRef, version, (byte) 1));
  }

  private static Map<Long, Scope> scope(Fact fact) {
    return Map.of(42L, new Scope("scope", Map.of(fact.ref(), fact)));
  }

  private static Root single(AddressTable table) {
    return root(scope(fact(42, "policy", "table", table.version())), Map.of("table", table));
  }

  private static void publish(Fixture fixture, Root root) {
    fixture.store.publish(fixture.store.beginAuthentication(root.kind()), root);
  }

  private static ApprovalOwnerSnapshotStore.Read read(Fixture fixture, long tenant) {
    return fixture.store.capture(NETWORK, tenant, "scope", "source", "epoch", "instance", "boot");
  }

  @Test void sharedTablesAndDifferentVersionsUseTheFixedTenantAndMetadata() {
    var v1 = table("v1", 10, AddressClass.PRIVATE);
    var v2 = table("v2", 10, AddressClass.NEVER_ALLOWED);
    Map<String, AddressTable> tables = new LinkedHashMap<>();
    tables.put("next", v2);
    tables.put("first", v1);
    Map<Long, Scope> tenants = new LinkedHashMap<>();
    tenants.put(43L, new Scope("scope", Map.of("policy", fact(43, "policy", "first", "v1"))));
    tenants.put(42L, new Scope("scope", Map.of("policy", fact(42, "policy", "next", "v2"),
        "shared", fact(42, "shared", "first", "v1"), "gone", new Fact("gone", null))));
    Root root = root(tenants, tables);
    tables.clear();
    tenants.clear();
    assertEquals(List.of("first", "next"), new ArrayList<>(root.networkTables().keySet()));
    assertEquals(List.of(42L, 43L), new ArrayList<>(root.tenants().keySet()));
    assertThrows(UnsupportedOperationException.class, root.networkTables()::clear);
    assertThrows(UnsupportedOperationException.class, root.tenants()::clear);
    Fixture fixture = new Fixture();
    publish(fixture, root);
    try (var a = read(fixture, 42); var b = read(fixture, 43)) {
      var next = a.networkValues("policy");
      var shared = a.networkValues("shared");
      var otherTenant = b.networkValues("policy");
      var tombstone = a.networkValues("gone");
      var missing = a.networkValues("unknown");
      assertThrows(OwnerSnapshotException.class, () -> a.networkValues("bad ref"));
      a.finishRead();
      b.finishRead();
      assertEquals(PRESENT, next.presence());
      assertSame(v2, next.table());
      assertSame(v1, shared.table());
      assertSame(shared.table(), otherTenant.table());
      assertEquals(43, otherTenant.binding().request().tenantId());
      assertEquals(b.metadata(), otherTenant.metadata());
      assertEquals(a.metadata(), next.metadata());
      for (var absent : List.of(tombstone, missing)) {
        assertEquals(ABSENT, absent.presence());
        assertEquals(next.metadata(), absent.metadata());
        assertNull(absent.binding());
        assertNull(absent.table());
      }
    }
  }

  @Test void rejectsIncompleteWronglyBoundAndExtraneousTables() {
    var table = table("v1", 10, AddressClass.PRIVATE);
    var good = scope(fact(42, "policy", "table", "v1"));
    assertEquals(Map.of("table", table), root(good, Map.of("table", table)).networkTables());
    assertEquals(Map.of(), root(Map.of(42L, new Scope("scope", Map.of())), Map.of()).networkTables());
    assertEquals(Map.of(), root(scope(new Fact("gone", null)), Map.of()).networkTables());
    for (Runnable candidate : List.<Runnable>of(
        () -> root(good, Map.of()),
        () -> root(good, Map.of("other", table)),
        () -> root(good, Map.of("table", table, "other", table)),
        () -> root(good, Map.of("table", table("v2", 10, AddressClass.PRIVATE))),
        () -> root(scope(new Fact("policy", binding(42, "policy", "table", "v1", (byte) 2))), Map.of("table", table)),
        () -> root(scope(fact(43, "policy", "table", "v1")), Map.of("table", table)),
        () -> root(scope(new Fact("wrong", binding(42, "policy", "table", "v1", (byte) 1))), Map.of("table", table)),
        () -> root(scope(new Fact("gone", null)), Map.of("table", table)),
        () -> root(good, Map.of("bad ref", table)),
        () -> binding(42, "policy", null, "v1", (byte) 1),
        () -> new Root(Kind.CONFIG, "source", "epoch", 1, "d1", null,
            Map.of(42L, new Scope("scope", Map.of())), Map.of("table", table), lease("lease", 10)))) {
      assertEquals("INVALID_INPUT", assertThrows(OwnerContractException.class, candidate::run).getMessage());
    }
    Fixture fixture = new Fixture();
    fixture.publish(ApprovalOwnerSnapshotStoreTest.root(1, "d1"));
    try (var secret = fixture.read()) {
      assertThrows(OwnerSnapshotException.class, () -> secret.networkValues("ref"));
      secret.finishRead();
    }
  }

  @Test void canonicalTableOrderAndOrderedBindingEqualitySurviveByteMutation() {
    var v4 = entry(10, 8, AddressClass.PRIVATE);
    var longer = entry(10, 16, AddressClass.GLOBAL);
    var unsigned = entry(200, 8, AddressClass.GLOBAL);
    var v6 = new AddressEntry(new Cidr(new byte[16], 0), AddressClass.NEVER_ALLOWED);
    var expected = List.of(v4, longer, unsigned, v6);
    var original = new ArrayList<>(List.of(v6, unsigned, longer, v4));
    byte[] digest = {1, 2};
    var first = new AddressTable("v1", digest, original);
    var equal = new AddressTable("v1", digest, expected);
    var request = new NetworkRequest(42, "notify.example.invalid", 443, "policy", "v");
    var binding = new NetworkBinding(request, List.of(v4.prefix(), v6.prefix()), "table", "v1", digest,
        NetworkState.APPROVED);
    var sameBinding = new NetworkBinding(request, binding.approvedCidrs(), "table", "v1", digest, NetworkState.APPROVED);
    original.clear();
    digest[0] = 99;
    first.digest()[0] = 99;
    binding.addressTableDigest()[0] = 99;
    v4.prefix().network()[0] = 99;
    assertEquals(expected, first.prefixes());
    assertEquals(equal, first);
    assertEquals(equal.hashCode(), first.hashCode());
    assertEquals(sameBinding, binding);
    assertEquals(sameBinding.hashCode(), binding.hashCode());
    assertNotEquals(binding, new NetworkBinding(request, List.of(v6.prefix(), v4.prefix()), "table",
        "v1", new byte[] {1, 2}, NetworkState.APPROVED));
    for (var duplicate : List.of(v4, entry(10, 8, AddressClass.NEVER_ALLOWED))) {
      assertThrows(OwnerContractException.class, () -> new AddressTable("v1", new byte[] {1}, List.of(v4, duplicate)));
    }
  }

  @Test void sameDeclarationWithChangedPrefixOrClassCannotRenewEvenAfterAdmission() {
    var initial = table("v1", 10, AddressClass.PRIVATE);
    for (var changed : List.of(table("v1", 11, AddressClass.PRIVATE), table("v1", 10, AddressClass.NEVER_ALLOWED))) {
      Fixture fixture = new Fixture();
      publish(fixture, single(initial));
      fixture.mode = AdmissionMode.CONTINUOUS;
      try (var control = read(fixture, 42)) {
        var staged = control.networkValues("policy");
        publish(fixture, single(table("v1", 10, AddressClass.PRIVATE)));
        control.finishRead();
        assertEquals(initial, staged.table());
      }
      try (var pending = read(fixture, 42)) {
        pending.networkValues("policy");
        fixture.calls.clear();
        assertThrows(OwnerSnapshotException.class, () -> publish(fixture, single(changed)));
        assertEquals(List.of("load", "authenticate"), fixture.calls);
        assertThrows(OwnerSnapshotException.class, pending::finishRead);
        assertThrows(OwnerSnapshotException.class, () -> read(fixture, 42));
      }
    }
  }

  @Test void differentGenerationFencesStagedValuesButFreshReadSeesB() {
    var a = single(table("v1", 10, AddressClass.PRIVATE));
    var b = new Root(NETWORK, "source", "epoch", 2, "d2", "d1", a.tenants(),
        Map.of("table", table("v1", 11, AddressClass.PRIVATE)), lease("next", 20));
    Fixture fixture = new Fixture();
    publish(fixture, a);
    fixture.mode = AdmissionMode.CONTINUOUS;
    try (var old = read(fixture, 42)) {
      old.networkValues("policy"); // Staged only. Failure below discards it.
      publish(fixture, b);
      assertThrows(OwnerSnapshotException.class, old::finishRead);
      assertThrows(OwnerSnapshotException.class, () -> old.networkValues("policy"));
    }
    try (var fresh = read(fixture, 42)) {
      var staged = fresh.networkValues("policy");
      fresh.finishRead();
      assertEquals(2, staged.metadata().semanticGeneration());
      assertSame(b.networkTables().get("table"), staged.table());
    }
  }

  @Test void renewalKeepsOriginalLeaseAndDoesNotExpireB() {
    var a = single(table("v1", 10, AddressClass.PRIVATE));
    var b = new Root(NETWORK, "source", "epoch", 1, "d1", null, a.tenants(),
        Map.of("table", table("v1", 10, AddressClass.PRIVATE)), lease("next", 20));
    Fixture fixture = new Fixture();
    publish(fixture, a);
    fixture.mode = AdmissionMode.CONTINUOUS;
    try (var early = read(fixture, 42); var late = read(fixture, 42)) {
      late.networkValues("policy");
      publish(fixture, b);
      var staged = early.networkValues("policy");
      early.finishRead();
      assertSame(a.networkTables().get("table"), staged.table());
      fixture.time = new Bounds(BASE.plusSeconds(9), BASE.plusSeconds(10), 2, "trusted");
      assertThrows(OwnerSnapshotException.class, late::finishRead);
      try (var renewed = read(fixture, 42)) {
        var copy = renewed.networkValues("policy");
        renewed.finishRead();
        assertSame(b.networkTables().get("table"), copy.table());
        assertEquals(staged.metadata(), copy.metadata());
      }
    }
  }

  @Test void lifecycleFailuresDiscardCopiesAndFinallyReleaseTheGlobalQuota() {
    Fixture fixture = new Fixture();
    Root root = single(table("v1", 10, AddressClass.PRIVATE));
    publish(fixture, root);
    var finished = read(fixture, 42);
    var pending = read(fixture, 42);
    try {
      var committed = finished.networkValues("policy");
      pending.networkValues("missing"); // ABSENT is also provisional.
      finished.finishRead();
      fixture.store.fence(NETWORK);
      finished.finishRead();
      assertEquals(PRESENT, committed.presence());
      assertThrows(OwnerSnapshotException.class, pending::finishRead);
    } finally {
      pending.close();
      finished.close();
    }
    publish(fixture, root);
    var handles = new ArrayList<ApprovalOwnerSnapshotStore.Read>();
    try {
      for (int i = 0; i < 32; i++) handles.add(read(fixture, 42));
      assertThrows(OwnerSnapshotException.class, () -> read(fixture, 42));
      var closed = handles.get(0);
      closed.networkValues("policy");
      closed.close();
      assertThrows(OwnerSnapshotException.class, closed::finishRead);
      assertThrows(OwnerSnapshotException.class, () -> closed.networkValues("policy"));
      try (var replacement = read(fixture, 42)) {
        replacement.networkValues("policy");
        fixture.store.close();
        assertThrows(OwnerSnapshotException.class, replacement::finishRead);
      }
    } finally {
      handles.forEach(ApprovalOwnerSnapshotStore.Read::close);
    }
  }

  @Test void defaultStoreCannotPublishTheSameValidNetworkRoot() {
    var root = single(table("v1", 10, AddressClass.PRIVATE));
    var control = new Fixture();
    publish(control, root);
    try (var read = read(control, 42)) { read.finishRead(); }
    try (var store = new ApprovalOwnerSnapshotStore()) {
      var cycle = store.beginAuthentication(NETWORK);
      var matchingBoot = new Root(NETWORK, "source", "epoch", 1, "d1", null, root.tenants(),
          root.networkTables(), new Lease("lease", cycle.instanceId(), cycle.bootNonce(), "trusted", BASE, BASE.plusSeconds(10)));
      assertThrows(OwnerSnapshotException.class, () -> store.publish(cycle, matchingBoot));
      assertThrows(OwnerSnapshotException.class,
          () -> store.capture(NETWORK, 42, "scope", "source", "epoch", cycle.instanceId(), cycle.bootNonce()));
    }
  }

  @Test void nodeBudgetAcceptsExactlyFiftyThousandAcrossThreeTables() {
    var tables = Map.of("a", ipv6Table(8192), "b", ipv6Table(8192), "c", ipv6Table(256));
    Map<String, Fact> facts = new HashMap<>();
    for (String key : tables.keySet()) facts.put(key, fact(42, key, key, "v"));
    // 16 root/lease/map nodes + 4 tenant/scope nodes + 3*(15 fact + 5 table) + 3*16640 prefixes.
    assertEquals(3, root(Map.of(42L, new Scope("scope", facts)), tables).networkTables().size());
    var old = (NetworkBinding) facts.get("c").binding();
    facts.put("c", new Fact("c", new NetworkBinding(old.request(), List.of(tables.get("c").prefixes().get(0).prefix()),
        "c", "v", new byte[] {1}, NetworkState.APPROVED)));
    assertThrows(OwnerContractException.class, () -> root(Map.of(42L, new Scope("scope", facts)), tables));
  }

  @Test void byteBudgetIncludesBothSharedTablesAndLeaseAtExactBoundary() {
    String a = "甲".repeat(128), b = "乙".repeat(128);
    Map<Long, Scope> tenants = new HashMap<>();
    for (long tenant = 1; tenant <= 26; tenant++) {
      String tableRef = tenant <= 13 ? a : b;
      Map<String, Fact> facts = new HashMap<>();
      for (int i = 0; i < (tenant == 26 ? 80 : 100); i++) {
        String ref = (100 + i) + "丙".repeat(125);
        facts.put(ref, fact(tenant, ref, tableRef, "v"));
      }
      tenants.put(tenant, new Scope("scope", facts));
    }
    var tables = Map.of(a, ipv6Table(288), b, ipv6Table(288));
    // 130 root/lease/map + 26*29 scope + 2580*1619 fact + 2*411 table + 576*26 entry + lease padding.
    // Each IPv6 entry is 5 (record) + 19 (CIDR) + 2 (class) = 26 bytes.
    // Use a bounded instance ID for the extra bytes beyond the lease ID limit.
    var atLimit = new Lease("lease" + "x".repeat(123), "instance" + "x".repeat(479), "boot",
        "trusted", BASE, BASE.plusSeconds(10));
    assertEquals(2, withLease(tenants, tables, atLimit).networkTables().size());
    var over = new Lease(atLimit.leaseId(), atLimit.instanceId() + "x", "boot", "trusted", BASE, BASE.plusSeconds(10));
    assertThrows(OwnerContractException.class, () -> withLease(tenants, tables, over));
    var extraTableEntry = Map.of(a, tables.get(a), b, ipv6Table(289));
    assertThrows(OwnerContractException.class, () -> withLease(tenants, extraTableEntry, atLimit));
  }

  private static Root withLease(Map<Long, Scope> tenants, Map<String, AddressTable> tables, Lease lease) {
    return new Root(NETWORK, "source", "epoch", 1, "d1", null, tenants, tables, lease);
  }

  private static AddressTable ipv6Table(int size) {
    List<AddressEntry> entries = new ArrayList<>();
    for (int i = 0; i < size; i++) {
      byte[] address = new byte[16];
      address[14] = (byte) (i >>> 8);
      address[15] = (byte) i;
      entries.add(new AddressEntry(new Cidr(address, 128), AddressClass.GLOBAL));
    }
    return new AddressTable("v", new byte[] {1}, entries);
  }
}
