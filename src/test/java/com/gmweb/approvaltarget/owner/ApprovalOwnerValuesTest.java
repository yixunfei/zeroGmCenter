package com.gmweb.approvaltarget.owner;

import static com.gmweb.approvaltarget.owner.ApprovalOwnerValues.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class ApprovalOwnerValuesTest {
  private static final ApprovalOwnerRead.FreshnessWitness WITNESS = new ApprovalOwnerRead.FreshnessWitness() {};

  static OwnershipRequest ownership(long tenant, long user) {
    return new OwnershipRequest(tenant, user, "target-sentinel", Channel.PRIVATE_WEBHOOK,
        "https://notify.example.invalid/path?private=sentinel", "proof-sentinel", "proof-v1");
  }
  static NetworkRequest network(long tenant) {
    return new NetworkRequest(tenant, "notify.example.invalid", 443, "policy-sentinel", "policy-v1");
  }
  static SecretRequest secret(long tenant) { return new SecretRequest(tenant, "secret-sentinel", "secret-v1"); }
  static OwnershipBinding binding(OwnershipRequest request) {
    return new OwnershipBinding(request, "recipient-sentinel", "incarnation-1", "scope-v1", 1,
        OwnershipState.ACTIVE);
  }
  static Cidr cidr() { return new Cidr(new byte[] {10, 1, 0, 0}, 16); }

  @Test void resultsKeepCompleteBindingsAndRejectCrossTenantUserAndContradictoryTable() {
    OwnershipRequest request = ownership(42, 7);
    OwnershipBinding binding = binding(request);
    var valid = assertInstanceOf(ApprovalOwnershipMetadataOwner.Valid.class,
        ApprovalOwnershipMetadataOwner.valid(request, binding, WITNESS));
    assertSame(binding, valid.binding());
    assertEquals(request, valid.binding().request());
    assertInstanceOf(ApprovalOwnershipMetadataOwner.Invalid.class,
        ApprovalOwnershipMetadataOwner.valid(request, binding(ownership(42, 8)), WITNESS));
    assertInstanceOf(ApprovalOwnershipMetadataOwner.Unavailable.class,
        ApprovalOwnershipMetadataOwner.valid(request, binding(ownership(43, 7)), WITNESS));
    assertInstanceOf(ApprovalOwnershipMetadataOwner.Unavailable.class,
        ApprovalOwnershipMetadataOwner.valid(request, binding, null));

    NetworkRequest net = network(42);
    byte[] digest = {1, 2, 3};
    NetworkBinding policy = new NetworkBinding(net, List.of(cidr()), "table", "table-v1", digest, NetworkState.APPROVED);
    AddressTable table = new AddressTable("table-v1", digest,
        List.of(new AddressEntry(cidr(), AddressClass.PRIVATE)));
    var approved = assertInstanceOf(ApprovalNetworkMetadataOwner.Approved.class,
        ApprovalNetworkMetadataOwner.approved(net, policy, table, WITNESS));
    assertSame(policy, approved.binding());
    assertSame(table, approved.table());
    assertInstanceOf(ApprovalNetworkMetadataOwner.Unavailable.class,
        ApprovalNetworkMetadataOwner.approved(network(43), policy, table, WITNESS));
    assertInstanceOf(ApprovalNetworkMetadataOwner.Denied.class,
        ApprovalNetworkMetadataOwner.approved(new NetworkRequest(42, "notify.example.invalid", 444,
            "policy-sentinel", "policy-v1"), policy, table, WITNESS));
    assertInstanceOf(ApprovalNetworkMetadataOwner.Unavailable.class,
        ApprovalNetworkMetadataOwner.approved(net, policy,
            new AddressTable("table-v2", digest, List.of(new AddressEntry(cidr(), AddressClass.PRIVATE))), WITNESS));

    SecretRequest secret = secret(42);
    SecretBinding current = new SecretBinding(42, secret.secretRef(), "secret-v1", "acl-v1",
        SecretState.ACTIVE, ExactVersionCapability.IMMUTABLE_EXACT);
    assertInstanceOf(ApprovalSecretMetadataOwner.Current.class,
        ApprovalSecretMetadataOwner.current(secret, current, WITNESS));
    assertTrue(current.matchesExpectedVersion(secret));
    assertFalse(current.matchesExpectedVersion(new SecretRequest(42, secret.secretRef(), "secret-v2")));
    assertInstanceOf(ApprovalSecretMetadataOwner.Unavailable.class,
        ApprovalSecretMetadataOwner.current(secret(43), current, WITNESS));
    assertInstanceOf(ApprovalSecretMetadataOwner.Unavailable.class,
        ApprovalSecretMetadataOwner.current(new SecretRequest(42, "different", "secret-v1"), current, WITNESS));
  }

  @Test void boundedFieldsCanonicalSyntaxAndStrictUnicode() {
    String ref128 = "r".repeat(128), version64 = "v".repeat(64), id256 = "i".repeat(256);
    String base = "https://notify.example.invalid/";
    String endpoint512 = base + "a".repeat(512 - base.length());
    OwnershipRequest max = new OwnershipRequest(Long.MAX_VALUE, Long.MAX_VALUE, ref128,
        Channel.PRIVATE_IM, endpoint512, ref128, version64);
    assertEquals(512, max.canonicalEndpoint().length());
    assertEquals(id256, new OwnershipBinding(max, id256, id256, version64, Long.MAX_VALUE,
        OwnershipState.ACTIVE).stableRecipientId());
    assertEquals(65535, new NetworkRequest(1, "notify.example.invalid", 65535, ref128, version64).port());
    for (Runnable bad : List.<Runnable>of(
        () -> new SecretRequest(0, "ref", "v"),
        () -> new SecretRequest(1, "r".repeat(129), "v"),
        () -> new SecretRequest(1, "r", "v".repeat(65)),
        () -> new SecretRequest(1, "\ud800", "v"),
        () -> new SecretRequest(1, "\ud801", "v"),
        () -> new SecretRequest(1, "e\u0301", "v"),
        () -> new SecretRequest(1, "space ref", "v"),
        () -> new OwnershipBinding(max, "i".repeat(257), "i", "v", 1, OwnershipState.ACTIVE),
        () -> new OwnershipBinding(max, "i", "i", "v", 0, OwnershipState.ACTIVE),
        () -> new OwnershipBinding(max, "i", "i", "v", 1, null),
        () -> new OwnershipRequest(1, 1, "r", null, endpoint512, "p", "v"),
        () -> new OwnershipRequest(1, 1, "r", Channel.PRIVATE_IM, endpoint512 + "a", "p", "v"),
        () -> new OwnershipRequest(1, 1, "r", Channel.PRIVATE_IM, "https://notify.example.invalid", "p", "v"),
        () -> new NetworkRequest(1, "NOTIFY.example.invalid", 443, "p", "v"),
        () -> new NetworkRequest(1, "127.0.0.1", 443, "p", "v"),
        () -> new NetworkRequest(1, "notify.example.invalid", 0, "p", "v"),
        () -> new NetworkRequest(1, "notify.example.invalid", 65536, "p", "v"),
        () -> new SecretBinding(1, "s", "v", "v", SecretState.ACTIVE, null),
        () -> new Cidr(new byte[] {10, 1, 0, 1}, 16))) {
      assertThrows(OwnerContractException.class, bad::run);
    }
    assertEquals("\ud83d\ude00", new SecretRequest(1, "\ud83d\ude00", "v").secretRef());
  }

  @Test void collectionsAndBinaryAreDeeplyCopiedAndLimitsAreRejected() {
    byte[] address = {10, 1, 0, 0}, digest = {4, 5};
    Cidr prefix = new Cidr(address, 16);
    List<Cidr> cidrs = new ArrayList<>(Collections.nCopies(64, prefix));
    List<AddressEntry> entries = new ArrayList<>();
    for (int i = 0; i < 8192; i++) {
      entries.add(new AddressEntry(new Cidr(new byte[] {10, 1, (byte) (i >>> 8), (byte) i}, 32),
          AddressClass.PRIVATE));
    }
    NetworkBinding binding = new NetworkBinding(network(42), cidrs, "table", "v1", digest, NetworkState.APPROVED);
    AddressTable table = new AddressTable("v1", digest, entries);
    address[0] = 99; digest[0] = 99; cidrs.clear(); entries.clear();
    assertEquals(64, binding.approvedCidrs().size());
    assertEquals(8192, table.prefixes().size());
    assertEquals(10, prefix.network()[0]);
    assertEquals(4, binding.addressTableDigest()[0]);
    assertEquals(4, table.digest()[0]);
    byte[] exposed = table.digest(); exposed[0] = 99;
    byte[] exposedNetwork = prefix.network(); exposedNetwork[0] = 99;
    assertEquals(4, table.digest()[0]);
    assertEquals(10, table.prefixes().get(0).prefix().network()[0]);
    assertThrows(UnsupportedOperationException.class, () -> binding.approvedCidrs().clear());
    assertThrows(UnsupportedOperationException.class, () -> table.prefixes().clear());
    assertThrows(OwnerContractException.class, () -> new NetworkBinding(network(42),
        Collections.nCopies(65, prefix), "table", "v1", new byte[] {1}, NetworkState.APPROVED));
    assertThrows(OwnerContractException.class, () -> new AddressTable("v1", new byte[] {1},
        Collections.nCopies(8193, new AddressEntry(prefix, AddressClass.PRIVATE))));
    assertThrows(OwnerContractException.class, () -> new AddressTable("v1", new byte[65], List.of()));
    assertThrows(OwnerContractException.class, () -> new AddressTable("v1", new byte[] {1}, List.of()));
  }

  @Test void fixedStringsAndErrorsNeverContainInputOrStack() {
    OwnershipRequest request = ownership(42, 7);
    var result = ApprovalOwnershipMetadataOwner.valid(request, binding(request), WITNESS);
    for (Object value : List.of(request, binding(request), result, network(42), secret(42), cidr(),
        ApprovalOwnershipMetadataOwner.invalid(), ApprovalNetworkMetadataOwner.denied(),
        ApprovalSecretMetadataOwner.missing(), ApprovalExactSecretReader.unavailable())) {
      assertFalse(value.toString().contains("sentinel"));
      assertFalse(value.toString().contains("example.invalid"));
      assertFalse(value.toString().contains("-v1"));
    }
    OwnerContractException failure = assertThrows(OwnerContractException.class,
        () -> new SecretRequest(1, "sentinel".repeat(40), "v"));
    assertEquals("INVALID_INPUT", failure.getMessage());
    assertEquals("OwnerContractException", failure.toString());
    assertNull(failure.getCause());
    assertEquals(0, failure.getStackTrace().length);
    assertEquals("UNAVAILABLE", ((ApprovalExactSecretReader.Unavailable)
        ApprovalExactSecretReader.unavailable()).code());
  }
}
