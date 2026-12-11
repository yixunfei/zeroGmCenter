package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.config.ApprovalConfigDecoder;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Present;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.RefDomain;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;

/** Local checks complement, but never replace, trusted CONFIG admission. */
final class ApprovalOwnerConfigValidation {
  private static final int MAX_INPUT = 1_048_576;
  private ApprovalOwnerConfigValidation() {}

  static void check(Root candidate, ConfigProof proof, Root continuous) {
    ConfigPayload payload = candidate.configPayload();
    if (payload == null || proof == null || !proof.pairedWith(payload)
        || payload.size() > MAX_INPUT - proof.size()) throw OwnerInput.invalid();
    // The decoder retains no byte arrays; this bounded copy and the decoder's copy are temporary.
    var decoded = ApprovalConfigDecoder.decode(payload.bytesCopy()).tenants();
    if (decoded.size() != candidate.tenants().size()) throw OwnerInput.invalid();
    for (var entry : candidate.tenants().entrySet()) {
      var slot = decoded.get(entry.getKey());
      var scope = entry.getValue();
      if (slot == null || slot.refDomain() != RefDomain.ALL_LEGAL_ROUTE_REFS_V1
          || !slot.scopeId().equals(scope.scopeId()) || !slot.fact().equals(scope.configFact()))
        throw OwnerInput.invalid();
      if (continuous != null) {
        var prior = continuous.tenants().get(entry.getKey());
        if (prior != null && prior.configFact() instanceof Present before && scope.configFact() instanceof Present after
            && before.binding().revision().equals(after.binding().revision())
            && !before.binding().equals(after.binding())) throw OwnerInput.invalid();
      }
    }
  }
}
