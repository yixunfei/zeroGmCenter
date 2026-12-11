package com.gmweb.service;

import com.gmweb.approvaltarget.config.ApprovalConfigYaml;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigCandidate;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import static com.gmweb.service.UnverifiedApprovalTarget.Error;

/** Offline candidate classification; shared parsing does not authenticate the source. */
final class TenantApprovalTargetConfigLoader {
  static final int MAX_BYTES = ApprovalConfigYaml.MAX_BYTES, MAX_EVENTS = ApprovalConfigYaml.MAX_EVENTS;
  static final int MAX_DEPTH = ApprovalConfigYaml.MAX_DEPTH, MAX_SCALAR = ApprovalConfigYaml.MAX_SCALAR;
  static final int MAX_TENANTS = ApprovalConfigYaml.MAX_TENANTS, MAX_TARGETS = ApprovalConfigYaml.MAX_TARGETS;
  record Parsed(Error error, Map<Long, UnverifiedApprovalTarget.Entry> tenants) {
    Parsed { tenants = Map.copyOf(tenants); }
    @Override public String toString() { return "TenantApprovalTargetConfigLoader.Parsed"; }
  }
  Parsed read(InputStream input) {
    var result = ApprovalConfigYaml.read(input);
    Map<Long, UnverifiedApprovalTarget.Entry> entries = new LinkedHashMap<>();
    result.tenants().forEach((id, entry) -> {
      if (entry.error() != ApprovalConfigYaml.Error.NONE) {
        entries.put(id, UnverifiedApprovalTarget.Entry.invalid(Error.valueOf(entry.error().name())));
      } else {
        var b = entry.binding();
        Map<String, UnverifiedApprovalTarget.Candidate> candidates = new LinkedHashMap<>();
        b.candidates().forEach((key, c) -> candidates.put(key, candidate(c)));
        var tenant = new UnverifiedApprovalTarget.Tenant(id, b.enabled(), b.revision(), b.fingerprint(), candidates);
        entries.put(id, new UnverifiedApprovalTarget.Entry(tenant, Error.NONE));
      }
    });
    return new Parsed(Error.valueOf(result.error().name()), entries);
  }
  private static UnverifiedApprovalTarget.Candidate candidate(ConfigCandidate c) {
    return new UnverifiedApprovalTarget.Candidate(c.tenantId(), c.userId(), c.targetRef(), c.channel(),
        c.canonicalEndpoint(), c.canonicalHost(), c.port(), c.authMode(), c.authProtocol(), c.secretRef(),
        c.secretVersion(), c.ownershipProofRef(), c.ownershipProofVersion(), c.networkPolicyRef(),
        c.networkPolicyVersion());
  }
}
