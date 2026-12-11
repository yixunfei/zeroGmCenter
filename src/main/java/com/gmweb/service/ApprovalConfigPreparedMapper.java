package com.gmweb.service;

import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigBinding;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigCandidate;
import com.gmweb.service.UnverifiedApprovalTarget.Candidate;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.gmweb.service.PreparedApprovalValueChecks.require;

/** Copies complete configuration values only; it does not authenticate a publication or perform a read. */
final class ApprovalConfigPreparedMapper {
  private ApprovalConfigPreparedMapper() {}

  static Candidate toCandidate(ConfigCandidate c) {
    try {
      require(c != null);
      return new Candidate(c.tenantId(), c.userId(), c.targetRef(), c.channel(), c.canonicalEndpoint(),
          c.canonicalHost(), c.port(), c.authMode(), c.authProtocol(), c.secretRef(), c.secretVersion(),
          c.ownershipProofRef(), c.ownershipProofVersion(), c.networkPolicyRef(), c.networkPolicyVersion());
    } catch (RuntimeException ignored) {
      throw new PreparedApprovalValuesException();
    }
  }

  static PreparedApprovalTargetConfig toPrepared(ConfigBinding binding) {
    try {
      require(binding != null);
      Map<String, ConfigCandidate> input = binding.candidates();
      require(input.size() <= 100 && binding.tombstones().size() <= 100
          && input.size() + binding.tombstones().size() <= 100);
      Map<String, Candidate> mapped = new LinkedHashMap<>();
      for (var entry : input.entrySet()) {
        require(mapped.size() < 100);
        mapped.put(entry.getKey(), toCandidate(entry.getValue()));
      }
      return PreparedApprovalTargetConfig.structurallyChecked(binding.schemaVersion(), binding.tenantId(),
          binding.enabled(), binding.revision(), binding.fingerprint(), mapped, binding.tombstones());
    } catch (RuntimeException ignored) {
      throw new PreparedApprovalValuesException();
    }
  }
}
