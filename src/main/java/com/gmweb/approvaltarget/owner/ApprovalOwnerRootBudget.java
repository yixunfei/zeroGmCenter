package com.gmweb.approvaltarget.owner;

import java.util.Map;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerValues.*;
import static com.gmweb.approvaltarget.config.ApprovalConfigValues.*;

/**
 * Local accounting, without materializing an encoding. Each value has a one-byte tag and one node.
 * Containers have a four-byte count; map keys and values are child nodes (no entry wrapper).
 * Strings and digests have a four-byte length; numbers, enums, instants and CIDRs have fixed
 * shapes. Root is depth one. This covers built values, independently of any future wire envelope.
 */
final class ApprovalOwnerRootBudget {
  private static final int MAX_BYTES = 4 * 1024 * 1024;
  private static final int MAX_NODES = 50_000;
  private int bytes;
  private int nodes;

  static void check(String source, String epoch, String digest, String parent,
      Map<Long, Scope> tenants, Map<String, AddressTable> tables, Lease lease, ConfigPayload payload) {
    var budget = new ApprovalOwnerRootBudget();
    budget.container(1);
    budget.add(2, 1); // kind
    budget.text(2, source);
    budget.text(2, epoch);
    budget.add(2, Long.BYTES); // generation
    budget.text(2, digest);
    if (parent == null) budget.add(2, 0);
    else budget.text(2, parent);
    budget.lease(lease);
    if (payload != null) budget.add(2, Integer.BYTES + payload.size());
    budget.container(2); // tenants
    for (var entry : tenants.entrySet()) {
      budget.add(3, Long.BYTES); // tenant key
      budget.scope(entry.getValue());
    }
    budget.container(2); // networkTables
    for (var entry : tables.entrySet()) {
      budget.text(3, OwnerInput.ref(entry.getKey()));
      budget.table(entry.getValue());
    }
  }

  private void lease(Lease lease) {
    container(2);
    text(3, lease.leaseId());
    text(3, lease.instanceId());
    text(3, lease.bootNonce());
    text(3, lease.timeBase());
    add(3, 12); // epoch seconds + nanos
    add(3, 12);
  }

  private void scope(Scope scope) {
    container(3);
    text(4, scope.scopeId());
    container(4); // facts
    for (var entry : scope.facts().entrySet()) {
      text(5, entry.getKey());
      container(5); // fact
      text(6, entry.getValue().ref());
      binding(entry.getValue().binding());
    }
    if (scope.configFact() != null) configFact(scope.configFact());
  }

  private void configFact(TenantFact fact) {
    if (fact instanceof Absent) { add(4, 0); return; }
    container(4);
    if (fact instanceof Present p) {
      var b = p.binding();
      add(5, Integer.BYTES); add(5, Long.BYTES); add(5, 1);
      text(5, b.revision()); text(5, b.fingerprint());
      container(5);
      for (var entry : b.candidates().entrySet()) {
        text(6, entry.getKey()); candidate(entry.getValue());
      }
      container(5);
      for (var ref : b.tombstones()) text(6, ref);
    } else if (fact instanceof Invalid i) {
      add(5, 1); container(5);
      for (var entry : i.partials().entrySet()) {
        text(6, entry.getKey()); partial(entry.getValue());
      }
    } else throw OwnerInput.invalid();
  }

  private void candidate(ConfigCandidate c) {
    container(6);
    add(7, Long.BYTES); add(7, Long.BYTES); text(7, c.targetRef()); text(7, c.channel());
    text(7, c.canonicalEndpoint()); text(7, c.canonicalHost()); add(7, Integer.BYTES);
    text(7, c.authMode()); text(7, c.authProtocol()); text(7, c.secretRef());
    text(7, c.secretVersion()); text(7, c.ownershipProofRef()); text(7, c.ownershipProofVersion());
    text(7, c.networkPolicyRef()); text(7, c.networkPolicyVersion());
  }

  private void partial(PartialCandidate p) {
    container(6);
    add(7, Long.BYTES); text(7, p.targetRef());
    add(7, p.userId().isPresent() ? Long.BYTES : 0);
    optionalText(p.channel()); optionalText(p.canonicalEndpoint()); optionalText(p.canonicalHost());
    add(7, p.port().isPresent() ? Integer.BYTES : 0);
    optionalText(p.authMode()); optionalText(p.authProtocol()); optionalText(p.secretRef());
    optionalText(p.secretVersion()); optionalText(p.ownershipProofRef()); optionalText(p.ownershipProofVersion());
    optionalText(p.networkPolicyRef()); optionalText(p.networkPolicyVersion());
  }

  private void optionalText(java.util.Optional<String> value) {
    if (value.isPresent()) text(7, value.get()); else add(7, 0);
  }

  private void binding(Object binding) {
    if (binding instanceof NetworkBinding network) {
      container(6);
      container(7); // request
      add(8, Long.BYTES);
      text(8, network.request().canonicalHost());
      add(8, Integer.BYTES); // port
      text(8, network.request().policyRef());
      text(8, network.request().expectedVersion());
      container(7); // approved CIDRs
      for (Cidr prefix : network.approvedCidrs()) cidr(8, prefix);
      text(7, network.tableRef());
      text(7, network.addressTableVersion());
      add(7, Integer.BYTES + network.digestBytes());
      add(7, 1); // state
    } else if (binding instanceof OwnershipBinding ownership) {
      ownership(ownership);
    } else if (binding instanceof SecretBinding secret) {
      container(6);
      add(7, Long.BYTES);
      text(7, secret.secretRef());
      text(7, secret.currentVersion());
      text(7, secret.aclVersion());
      add(7, 1); // state
      add(7, 1); // capability
    } else if (binding == null) {
      add(6, 0); // tombstone
    } else throw OwnerInput.invalid();
  }

  private void ownership(OwnershipBinding binding) {
    container(6);
    container(7); // request
    var request = binding.request();
    add(8, Long.BYTES);
    add(8, Long.BYTES);
    text(8, request.targetRef());
    add(8, 1); // channel
    text(8, request.canonicalEndpoint());
    text(8, request.proofRef());
    text(8, request.expectedVersion());
    text(7, binding.stableRecipientId());
    text(7, binding.identityIncarnation());
    text(7, binding.exclusiveScopeVersion());
    add(7, Long.BYTES);
    add(7, 1); // state
  }

  private void table(AddressTable table) {
    int start = bytes;
    container(3);
    text(4, table.version());
    add(4, Integer.BYTES + table.digestBytes());
    container(4); // entries
    for (AddressEntry entry : table.prefixes()) {
      container(5);
      cidr(6, entry.prefix());
      add(6, 1); // classification
    }
    if (bytes - start > 1024 * 1024) throw OwnerInput.invalid();
  }

  private void cidr(int depth, Cidr prefix) {
    add(depth, prefix.addressBytes() + 2); // family, address, prefix length
  }

  private void container(int depth) { add(depth, Integer.BYTES); }

  private void text(int depth, String value) {
    int length = 0;
    // OwnerInput has already bounded and validated each string, including surrogate pairs.
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c <= 0x7f) length++;
      else if (c <= 0x7ff) length += 2;
      else if (Character.isHighSurrogate(c)) {
        length += 4;
        i++;
      } else length += 3;
    }
    add(depth, Integer.BYTES + length);
  }

  private void add(int depth, int payloadBytes) {
    if (depth > 8 || nodes >= MAX_NODES || payloadBytes >= MAX_BYTES - bytes)
      throw OwnerInput.invalid();
    nodes++;
    bytes += 1 + payloadBytes;
  }
}
