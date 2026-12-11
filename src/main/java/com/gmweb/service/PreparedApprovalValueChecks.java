package com.gmweb.service;

import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.NetworkBinding;
import java.text.Normalizer;
import java.util.HashSet;

/** Pure bounds and value comparison; none of these checks authenticates a source. */
final class PreparedApprovalValueChecks {
  private PreparedApprovalValueChecks() {}

  static void require(boolean condition) {
    if (!condition) throw new PreparedApprovalValuesException();
  }

  static boolean text(String value, int max) {
    return value != null && !value.isEmpty() && value.length() <= max
        && Normalizer.isNormalized(value, Normalizer.Form.NFC)
        && value.codePoints().noneMatch(c -> (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)
            || Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c));
  }

  static boolean routeRevision(String value) {
    return value != null && !value.isBlank() && value.length() <= 64;
  }

  static boolean routeRef(String value) {
    return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
  }

  static boolean sha256(String value) { return value != null && value.matches("[0-9a-f]{64}"); }

  static void candidate(UnverifiedApprovalTarget.Candidate c, long tenant) {
    require(c != null && c.tenantId() == tenant && c.userId() > 0 && text(c.targetRef(), 128));
    require("PRIVATE_IM".equals(c.channel()) || "PRIVATE_WEBHOOK".equals(c.channel()));
    require(text(c.canonicalEndpoint(), 512) && text(c.canonicalHost(), 253));
    var uri = TenantApprovalTargetUri.parse(c.canonicalEndpoint());
    require(uri.endpoint().equals(c.canonicalEndpoint()) && uri.host().equals(c.canonicalHost())
        && uri.port() == c.port());
    require("BEARER".equals(c.authMode()) && "BEARER_V1".equals(c.authProtocol()));
    require(text(c.secretRef(), 128) && text(c.secretVersion(), 64)
        && text(c.ownershipProofRef(), 128) && text(c.ownershipProofVersion(), 64)
        && text(c.networkPolicyRef(), 128) && text(c.networkPolicyVersion(), 64));
  }

  static void networkShape(NetworkBinding network) {
    require(network != null && !network.approvedCidrs().isEmpty()
        && new HashSet<>(network.approvedCidrs()).size() == network.approvedCidrs().size());
  }

}
