package com.gmweb.service;

import java.util.Map;

/** Internal configuration values only; these do not establish ownership, network safety or permission. */
final class UnverifiedApprovalTarget {
  private UnverifiedApprovalTarget() {}

  enum Status { INVALID, UNAVAILABLE, DISABLED, CANDIDATES }
  enum Error { NONE, NOT_CONFIGURED, LOAD_FAILED, INPUT_INVALID, INPUT_BUDGET,
    TENANT_INVALID, CONFLICT, REVISION_REUSED, REVISION_LIMIT, TENANT_LIMIT }

  record Candidate(long tenantId, long userId, String targetRef, String channel,
      String canonicalEndpoint, String canonicalHost, int port, String authMode,
      String authProtocol, String secretRef, String secretVersion, String ownershipProofRef,
      String ownershipProofVersion, String networkPolicyRef, String networkPolicyVersion) {
    /** A value comparison only; it does not authenticate the source or grant permission. */
    boolean hasSameIdentity(long tenant, long user, String ref, String candidateChannel) {
      return tenantId == tenant && userId == user && targetRef.equals(ref) && channel.equals(candidateChannel);
    }
    TenantApprovalTargetFingerprint.Candidate fingerprintValue() {
      return new TenantApprovalTargetFingerprint.Candidate(tenantId, userId, targetRef, channel,
          canonicalEndpoint, canonicalHost, port, authMode, authProtocol, secretRef, secretVersion,
          ownershipProofRef, ownershipProofVersion, networkPolicyRef, networkPolicyVersion);
    }
    @Override public String toString() { return "UnverifiedApprovalTarget.Candidate"; }
  }

  static final class Tenant {
    private final long tenantId;
    private final boolean enabled;
    private final String revision, fingerprint;
    private final Map<String, Candidate> targets;

    Tenant(long tenantId, boolean enabled, String revision, String fingerprint, Map<String, Candidate> targets) {
      this.tenantId = tenantId;
      this.enabled = enabled;
      this.revision = revision;
      this.fingerprint = fingerprint;
      this.targets = Map.copyOf(targets);
    }
    long tenantId() { return tenantId; }
    boolean enabled() { return enabled; }
    String revision() { return revision; }
    String fingerprint() { return fingerprint; }
    int targetCount() { return targets.size(); }
    Candidate target(String ref) { return ref == null ? null : targets.get(ref); }
    @Override public String toString() { return "UnverifiedApprovalTarget.Tenant"; }
  }

  record Entry(Tenant tenant, Error error) {
    static Entry invalid(Error error) { return new Entry(null, error); }
    @Override public String toString() { return "UnverifiedApprovalTarget.Entry"; }
  }

  record View(Status status, Error error, Tenant tenant) {
    @Override public String toString() { return "UnverifiedApprovalTarget.View"; }
  }

  /** Capture this entire state once when several tenant views must be read consistently. */
  record State(Error error, Map<Long, Entry> tenants) {
    State { tenants = Map.copyOf(tenants); }
    View tenant(long tenantId) {
      if (tenantId <= 0) throw new IllegalArgumentException("invalid tenant");
      if (error != Error.NONE) return new View(error == Error.LOAD_FAILED
          ? Status.UNAVAILABLE : Status.INVALID, error, null);
      Entry entry = tenants.get(tenantId);
      if (entry == null) return new View(Status.INVALID, Error.NOT_CONFIGURED, null);
      if (entry.error() != Error.NONE) return new View(Status.INVALID, entry.error(), null);
      if (!entry.tenant().enabled()) return new View(Status.DISABLED, Error.NONE, null);
      return new View(Status.CANDIDATES, Error.NONE, entry.tenant());
    }
    @Override public String toString() { return "UnverifiedApprovalTarget.State"; }
  }
}
