package com.gmweb.approvaltarget.config;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import static com.gmweb.approvaltarget.config.ApprovalConfigValidation.*;

/** Bounded structural values only. Their construction does not authenticate any source. */
public final class ApprovalConfigValues {
  private ApprovalConfigValues() {}

  public record ConfigCandidate(long tenantId, long userId, String targetRef, String channel,
      String canonicalEndpoint, String canonicalHost, int port, String authMode,
      String authProtocol, String secretRef, String secretVersion, String ownershipProofRef,
      String ownershipProofVersion, String networkPolicyRef, String networkPolicyVersion) {
    public ConfigCandidate {
      positive(tenantId); positive(userId); text(targetRef, 128); ApprovalConfigValidation.channel(channel);
      text(canonicalEndpoint, 512); text(canonicalHost, 253);
      var uri = ApprovalConfigUri.parse(canonicalEndpoint);
      require(uri.endpoint().equals(canonicalEndpoint) && uri.host().equals(canonicalHost) && uri.port() == port);
      mode(authMode); protocol(authProtocol);
      text(secretRef, 128); text(secretVersion, 64); text(ownershipProofRef, 128);
      text(ownershipProofVersion, 64); text(networkPolicyRef, 128); text(networkPolicyVersion, 64);
    }
    @Override public String toString() { return "ConfigCandidate"; }
  }

  public record ConfigBinding(int schemaVersion, long tenantId, boolean enabled, String revision,
      String fingerprint, Map<String, ConfigCandidate> candidates, Set<String> tombstones) {
    public ConfigBinding {
      require(schemaVersion == 1); positive(tenantId); text(revision, 64);
      require(fingerprint != null && fingerprint.matches("[0-9a-f]{64}"));
      require(candidates != null && tombstones != null && candidates.size() <= 100
          && tombstones.size() <= 100 && candidates.size() + tombstones.size() <= 100);
      try {
        Map<String, ConfigCandidate> copy = new LinkedHashMap<>();
        for (var entry : candidates.entrySet()) {
          require(copy.size() < 100 && entry != null && entry.getValue() != null);
          var c = entry.getValue();
          require(c.tenantId() == tenantId && c.targetRef().equals(entry.getKey())
              && copy.putIfAbsent(entry.getKey(), c) == null);
        }
        Set<String> removed = new LinkedHashSet<>();
        for (String ref : tombstones) {
          text(ref, 128);
          require(copy.size() + removed.size() < 100 && !copy.containsKey(ref) && removed.add(ref));
        }
        candidates = Map.copyOf(copy); tombstones = Set.copyOf(removed);
      } catch (RuntimeException ignored) { throw new ConfigValueException(); }
    }
    @Override public String toString() { return "ConfigBinding"; }
  }

  public sealed interface TenantFact permits Present, Absent, Invalid {}
  public record Present(ConfigBinding binding) implements TenantFact {
    public Present { require(binding != null); }
    @Override public String toString() { return "Present"; }
  }
  public record Absent() implements TenantFact {
    @Override public String toString() { return "Absent"; }
  }
  public enum InvalidCode {
    STRUCTURE_INVALID, CONFLICT;
    @Override public String toString() { return "InvalidCode"; }
  }
  public record Invalid(InvalidCode code, Map<String, PartialCandidate> partials) implements TenantFact {
    public Invalid {
      require(code != null && partials != null && partials.size() <= 100);
      try {
        Map<String, PartialCandidate> copy = new LinkedHashMap<>();
        for (var entry : partials.entrySet()) {
          require(copy.size() < 100 && entry != null && entry.getValue() != null
              && entry.getValue().targetRef().equals(entry.getKey())
              && copy.putIfAbsent(entry.getKey(), entry.getValue()) == null);
        }
        partials = Map.copyOf(copy);
      } catch (RuntimeException ignored) { throw new ConfigValueException(); }
    }
    @Override public String toString() { return "Invalid"; }
  }

  public record PartialCandidate(long tenantId, String targetRef, OptionalLong userId,
      Optional<String> channel, Optional<String> canonicalEndpoint, Optional<String> canonicalHost,
      OptionalInt port, Optional<String> authMode, Optional<String> authProtocol,
      Optional<String> secretRef, Optional<String> secretVersion,
      Optional<String> ownershipProofRef, Optional<String> ownershipProofVersion,
      Optional<String> networkPolicyRef, Optional<String> networkPolicyVersion) {
    public PartialCandidate {
      positive(tenantId); text(targetRef, 128);
      require(userId != null && channel != null && canonicalEndpoint != null && canonicalHost != null
          && port != null && authMode != null && authProtocol != null && secretRef != null
          && secretVersion != null && ownershipProofRef != null && ownershipProofVersion != null
          && networkPolicyRef != null && networkPolicyVersion != null);
      if (userId.isPresent()) positive(userId.getAsLong());
      channel.ifPresent(ApprovalConfigValidation::channel);
      canonicalEndpoint.ifPresent(value -> {
        text(value, 512); require(ApprovalConfigUri.parse(value).endpoint().equals(value));
      });
      canonicalHost.ifPresent(value -> { text(value, 253); require(ApprovalConfigUri.host(value).equals(value)); });
      if (port.isPresent()) require(port.getAsInt() >= 1 && port.getAsInt() <= 65535);
      if (canonicalEndpoint.isPresent()) {
        var uri = ApprovalConfigUri.parse(canonicalEndpoint.get());
        if (canonicalHost.isPresent()) require(uri.host().equals(canonicalHost.get()));
        if (port.isPresent()) require(uri.port() == port.getAsInt());
      }
      authMode.ifPresent(ApprovalConfigValidation::mode); authProtocol.ifPresent(ApprovalConfigValidation::protocol);
      secretRef.ifPresent(value -> text(value, 128)); secretVersion.ifPresent(value -> text(value, 64));
      ownershipProofRef.ifPresent(value -> text(value, 128)); ownershipProofVersion.ifPresent(value -> text(value, 64));
      networkPolicyRef.ifPresent(value -> text(value, 128)); networkPolicyVersion.ifPresent(value -> text(value, 64));
    }
    @Override public String toString() { return "PartialCandidate"; }
  }

  public enum RefDomain {
    ALL_LEGAL_ROUTE_REFS_V1;
    @Override public String toString() { return "RefDomain"; }
  }
  public record DecodedTenant(String scopeId, RefDomain refDomain, TenantFact fact) {
    public DecodedTenant { text(scopeId, 512); require(refDomain != null && fact != null); }
    @Override public String toString() { return "DecodedTenant"; }
  }
  public record DecodedPublication(Map<Long, DecodedTenant> tenants) {
    public DecodedPublication {
      require(tenants != null && !tenants.isEmpty() && tenants.size() <= 64);
      try {
        Map<Long, DecodedTenant> copy = new LinkedHashMap<>();
        for (var entry : tenants.entrySet()) {
          require(copy.size() < 64 && entry != null && entry.getKey() != null && entry.getKey() > 0
              && entry.getValue() != null && copy.putIfAbsent(entry.getKey(), entry.getValue()) == null);
          TenantFact fact = entry.getValue().fact();
          if (fact instanceof Present p) require(p.binding().tenantId() == entry.getKey());
          if (fact instanceof Invalid i) for (var partial : i.partials().values())
            require(partial.tenantId() == entry.getKey());
        }
        tenants = Map.copyOf(copy);
      } catch (RuntimeException ignored) { throw new ConfigValueException(); }
    }
    @Override public String toString() { return "DecodedPublication"; }
  }
}
