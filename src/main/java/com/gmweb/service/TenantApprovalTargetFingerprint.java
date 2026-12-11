package com.gmweb.service;

import com.gmweb.approvaltarget.config.ApprovalConfigFingerprint;
import java.util.List;

/** Legacy facade over the shared v1 encoding. */
final class TenantApprovalTargetFingerprint {
  private TenantApprovalTargetFingerprint() {}
  record Candidate(long tenantId, long userId, String targetRef, String channel,
      String endpoint, String host, int port, String authMode, String authProtocol,
      String secretRef, String secretVersion, String proofRef, String proofVersion,
      String networkPolicyRef, String networkPolicyVersion) {
    @Override public String toString() { return "Candidate"; }
  }
  static String compute(long tenantId, boolean enabled, String revision, List<Candidate> values) {
    try {
      return ApprovalConfigFingerprint.compute(tenantId, enabled, revision, values.stream().map(c ->
          new ApprovalConfigFingerprint.Candidate(c.tenantId(), c.userId(), c.targetRef(), c.channel(),
              c.endpoint(), c.host(), c.port(), c.authMode(), c.authProtocol(), c.secretRef(), c.secretVersion(),
              c.proofRef(), c.proofVersion(), c.networkPolicyRef(), c.networkPolicyVersion())).toList());
    } catch (RuntimeException ignored) { throw new IllegalArgumentException("invalid Unicode"); }
  }
}
