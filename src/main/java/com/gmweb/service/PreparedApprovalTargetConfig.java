package com.gmweb.service;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.gmweb.service.PreparedApprovalValueChecks.*;

/** Complete tenant configuration data, shared by the event; this does not authenticate publication. */
final class PreparedApprovalTargetConfig {
  private final int schemaVersion;
  private final long tenantId;
  private final boolean enabled;
  private final String revision, fingerprint;
  private final Map<String, UnverifiedApprovalTarget.Candidate> candidates;
  private final Set<String> tombstones;

  private PreparedApprovalTargetConfig(int schemaVersion, long tenantId, boolean enabled,
      String revision, String fingerprint, Map<String, UnverifiedApprovalTarget.Candidate> candidates,
      Set<String> tombstones) {
    this.schemaVersion = schemaVersion;
    this.tenantId = tenantId;
    this.enabled = enabled;
    this.revision = revision;
    this.fingerprint = fingerprint;
    this.candidates = candidates;
    this.tombstones = tombstones;
  }

  /** Validates only bounded structure and associations, never publisher identity or currentness. */
  static PreparedApprovalTargetConfig structurallyChecked(int schemaVersion, long tenantId, boolean enabled,
      String revision, String fingerprint, Map<String, UnverifiedApprovalTarget.Candidate> candidates) {
    return structurallyChecked(schemaVersion, tenantId, enabled, revision, fingerprint, candidates, Set.of());
  }

  static PreparedApprovalTargetConfig structurallyChecked(int schemaVersion, long tenantId, boolean enabled,
      String revision, String fingerprint, Map<String, UnverifiedApprovalTarget.Candidate> candidates,
      Set<String> tombstones) {
    try {
      require(schemaVersion == 1 && tenantId > 0 && text(revision, 64) && sha256(fingerprint));
      require(candidates != null && tombstones != null);
      int candidateCount = candidates.size(), tombstoneCount = tombstones.size();
      require(candidateCount >= 0 && candidateCount <= 100 && tombstoneCount >= 0 && tombstoneCount <= 100
          && candidateCount + tombstoneCount <= 100);
      Map<String, UnverifiedApprovalTarget.Candidate> copy = new LinkedHashMap<>();
      Map<String, Long> endpointOwners = new HashMap<>();
      for (var entry : candidates.entrySet()) {
        require(copy.size() < 100 && entry != null);
        var c = entry.getValue();
        candidate(c, tenantId);
        require(Objects.equals(entry.getKey(), c.targetRef()) && copy.put(c.targetRef(), c) == null);
        Long previous = endpointOwners.putIfAbsent(c.canonicalEndpoint(), c.userId());
        require(previous == null || previous == c.userId());
      }
      Set<String> removed = new LinkedHashSet<>();
      for (String ref : tombstones) {
        require(copy.size() + removed.size() < 100 && text(ref, 128)
            && !copy.containsKey(ref) && removed.add(ref));
      }
      return new PreparedApprovalTargetConfig(schemaVersion, tenantId, enabled, revision, fingerprint,
          Map.copyOf(copy), Set.copyOf(removed));
    } catch (RuntimeException ignored) {
      throw new PreparedApprovalValuesException();
    }
  }

  int schemaVersion() { return schemaVersion; }
  long tenantId() { return tenantId; }
  boolean enabled() { return enabled; }
  String revision() { return revision; }
  String fingerprint() { return fingerprint; }
  Map<String, UnverifiedApprovalTarget.Candidate> candidates() { return candidates; }
  Set<String> tombstones() { return tombstones; }

  @Override public boolean equals(Object other) {
    if (!(other instanceof PreparedApprovalTargetConfig that)) return false;
    return schemaVersion == that.schemaVersion && tenantId == that.tenantId && enabled == that.enabled
        && revision.equals(that.revision) && fingerprint.equals(that.fingerprint)
        && candidates.equals(that.candidates) && tombstones.equals(that.tombstones);
  }
  @Override public int hashCode() {
    return Objects.hash(schemaVersion, tenantId, enabled, revision, fingerprint, candidates, tombstones);
  }
  @Override public String toString() { return "PreparedApprovalTargetConfig"; }
}
