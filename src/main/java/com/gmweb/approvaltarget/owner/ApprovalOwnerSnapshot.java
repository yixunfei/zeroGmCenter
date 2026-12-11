package com.gmweb.approvaltarget.owner;

import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.Arrays;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerValues.*;

/** Immutable full-scope shapes; constructing these values never authenticates a source. */
public final class ApprovalOwnerSnapshot {
  private ApprovalOwnerSnapshot() {}
  public enum Kind {
    CONFIG, OWNERSHIP, NETWORK, SECRET;
    @Override public String toString() { return "OwnerKind"; }
  }
  /** null binding is an explicit tombstone. Absence is valid only in an authenticated full scope. */
  public record Fact(String ref, Object binding) {
    public Fact {
      OwnerInput.ref(ref);
      if (binding != null && !(binding instanceof OwnershipBinding)
          && !(binding instanceof NetworkBinding) && !(binding instanceof SecretBinding)) throw OwnerInput.invalid();
    }
    @Override public String toString() { return "OwnerFact"; }
  }
  public record Scope(String scopeId, Map<String, Fact> facts, TenantFact configFact) {
    public Scope(String scopeId, Map<String, Fact> facts) { this(scopeId, facts, null); }
    public Scope {
      OwnerInput.text(scopeId, 512);
      if (facts == null || facts.size() > 100) throw OwnerInput.invalid();
      Map<String, Fact> copy = new TreeMap<>();
      for (var e : facts.entrySet()) {
        if (copy.size() >= 100 || e.getValue() == null || !Objects.equals(e.getKey(), e.getValue().ref()))
          throw OwnerInput.invalid();
        if (copy.put(e.getKey(), e.getValue()) != null) throw OwnerInput.invalid();
      }
      facts = Collections.unmodifiableMap(copy);
    }
    @Override public String toString() { return "OwnerScope"; }
  }
  public record Lease(String leaseId, String instanceId, String bootNonce, String timeBase,
      Instant notBefore, Instant notAfter) {
    public Lease {
      OwnerInput.ref(leaseId); OwnerInput.text(instanceId, 512); OwnerInput.text(bootNonce, 512);
      OwnerInput.version(timeBase); OwnerInput.required(notBefore); OwnerInput.required(notAfter);
      if (!notBefore.isBefore(notAfter)) throw OwnerInput.invalid();
    }
    @Override public String toString() { return "OwnerLease"; }
  }
  /** One bounded immutable semantic envelope, shared by the root and its durable mark. */
  public static final class ConfigPayload {
    private final byte[] bytes;
    private ConfigPayload(byte[] bytes) { this.bytes = bytes.clone(); }
    public static ConfigPayload boundedCopy(byte[] bytes) {
      checkBytes(bytes); return new ConfigPayload(bytes);
    }
    public byte[] bytesCopy() { return bytes.clone(); }
    int size() { return bytes.length; }
    @Override public boolean equals(Object other) {
      return other instanceof ConfigPayload that && Arrays.equals(bytes, that.bytes);
    }
    @Override public int hashCode() { return Arrays.hashCode(bytes); }
    @Override public String toString() { return "ConfigPayload"; }
  }
  /** One publication's bounded authentication envelope; never stored in an active root. */
  public static final class ConfigProof {
    private final byte[] bytes;
    private final ConfigPayload pairedPayload;
    private ConfigProof(byte[] bytes, ConfigPayload pairedPayload) {
      this.bytes = bytes.clone(); this.pairedPayload = pairedPayload;
    }
    public static ConfigProof boundedCopy(byte[] bytes) {
      checkBytes(bytes); return new ConfigProof(bytes, null);
    }
    public byte[] bytesCopy() { return bytes.clone(); }
    int size() { return bytes.length; }
    boolean pairedWith(ConfigPayload payload) { return pairedPayload != null && pairedPayload == payload; }
    @Override public String toString() { return "ConfigProof"; }
  }
  /** Freezes a publication's two inputs only after checking their combined size. Not an attestation. */
  public static final class ConfigInput {
    private final ConfigPayload payload;
    private final ConfigProof proof;
    private ConfigInput(ConfigPayload payload, ConfigProof proof) { this.payload = payload; this.proof = proof; }
    public static ConfigInput boundedCopy(byte[] semanticPayload, byte[] authenticatedEnvelope) {
      checkBytes(semanticPayload); checkBytes(authenticatedEnvelope);
      if (semanticPayload.length > 1_048_576 - authenticatedEnvelope.length) throw OwnerInput.invalid();
      ConfigPayload payload = new ConfigPayload(semanticPayload);
      return new ConfigInput(payload, new ConfigProof(authenticatedEnvelope, payload));
    }
    public ConfigPayload payload() { return payload; }
    public ConfigProof proof() { return proof; }
    @Override public String toString() { return "ConfigInput"; }
  }
  private static void checkBytes(byte[] bytes) {
    if (bytes == null || bytes.length > 1_048_576) throw OwnerInput.invalid();
  }
  public record Root(Kind kind, String sourceId, String epoch, long generation, String digest,
      String parentDigest, Map<Long, Scope> tenants, Map<String, AddressTable> networkTables, Lease lease,
      ConfigPayload configPayload) {
    public Root(Kind kind, String sourceId, String epoch, long generation, String digest,
        String parentDigest, Map<Long, Scope> tenants, Map<String, AddressTable> networkTables, Lease lease) {
      this(kind, sourceId, epoch, generation, digest, parentDigest, tenants, networkTables, lease, null);
    }
    /** Callers must keep the input maps stable during construction. */
    public Root {
      OwnerInput.required(kind); OwnerInput.version(sourceId); OwnerInput.version(epoch);
      OwnerInput.positive(generation); OwnerInput.version(digest);
      if (parentDigest != null) OwnerInput.version(parentDigest);
      OwnerInput.required(lease);
      try {
        if (tenants == null || tenants.isEmpty() || tenants.size() > 64 || networkTables == null
            || networkTables.size() > 6400 || (kind != Kind.NETWORK && !networkTables.isEmpty())
            || ((kind == Kind.CONFIG) != (configPayload != null)))
          throw OwnerInput.invalid();
        ApprovalOwnerRootBudget.check(sourceId, epoch, digest, parentDigest, tenants, networkTables, lease, configPayload);
        validateFacts(kind, tenants, networkTables);
        tenants = Collections.unmodifiableMap(new TreeMap<>(tenants));
        networkTables = Collections.unmodifiableMap(new TreeMap<>(networkTables));
      } catch (RuntimeException ignored) {
        throw OwnerInput.invalid();
      }
    }
    @Override public String toString() { return "OwnerRoot"; }
  }
  private static void validateFacts(Kind kind, Map<Long, Scope> tenants, Map<String, AddressTable> tables) {
    Set<String> referenced = new HashSet<>();
    for (var entry : tenants.entrySet()) {
      long tenant = OwnerInput.positive(entry.getKey());
      Scope scope = OwnerInput.required(entry.getValue());
      if (kind == Kind.CONFIG) {
        if (!scope.facts().isEmpty() || scope.configFact() == null) throw OwnerInput.invalid();
        if (scope.configFact() instanceof Present p && p.binding().tenantId() != tenant) throw OwnerInput.invalid();
        if (scope.configFact() instanceof Invalid i)
          for (var partial : i.partials().values()) if (partial.tenantId() != tenant) throw OwnerInput.invalid();
      } else if (scope.configFact() != null) throw OwnerInput.invalid();
      for (Fact fact : scope.facts().values()) {
        validateBinding(kind, tenant, fact);
        if (fact.binding() instanceof NetworkBinding binding) {
          if (!binding.matches(tables.get(binding.tableRef()))) throw OwnerInput.invalid();
          referenced.add(binding.tableRef());
        }
      }
    }
    if (!referenced.equals(tables.keySet())) throw OwnerInput.invalid();
  }
  private static void validateBinding(Kind kind, long tenant, Fact fact) {
    Object b = fact.binding();
    if (b == null) return;
    boolean valid = switch (kind) {
      case OWNERSHIP -> b instanceof OwnershipBinding o && o.request().tenantId() == tenant
          && o.request().proofRef().equals(fact.ref());
      case NETWORK -> b instanceof NetworkBinding n && n.request().tenantId() == tenant
          && n.request().policyRef().equals(fact.ref());
      case SECRET -> b instanceof SecretBinding s && s.tenantId() == tenant && s.secretRef().equals(fact.ref());
      case CONFIG -> false;
    };
    if (!valid) throw OwnerInput.invalid();
  }
}
