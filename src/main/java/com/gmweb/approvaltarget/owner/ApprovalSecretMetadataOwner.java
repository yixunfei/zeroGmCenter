package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.owner.ApprovalOwnerRead.FreshnessWitness;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.SecretBinding;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.SecretRequest;

/** Local-only version metadata, unrelated to the generic String secret resolvers. */
public interface ApprovalSecretMetadataOwner {
  Result metadata(ApprovalOwnerRead localRead, SecretRequest request);

  sealed interface Result permits Current, Missing, Unavailable {}

  final class Current implements Result {
    private final SecretBinding binding;
    private final FreshnessWitness witness;
    private Current(SecretBinding binding, FreshnessWitness witness) {
      this.binding = binding; this.witness = witness;
    }
    public SecretBinding binding() { return binding; }
    public FreshnessWitness witness() { return witness; }
    @Override public String toString() { return "ApprovalSecretMetadataOwner.Current"; }
  }
  final class Missing implements Result {
    private Missing() {}
    public String code() { return "MISSING"; }
    @Override public String toString() { return "ApprovalSecretMetadataOwner.Missing"; }
  }
  final class Unavailable implements Result {
    private Unavailable() {}
    public String code() { return "UNAVAILABLE"; }
    @Override public String toString() { return "ApprovalSecretMetadataOwner.Unavailable"; }
  }

  /** CURRENT describes the owner's fact; a different expected version must become INVALID in T1. */
  static Result current(SecretRequest request, SecretBinding binding, FreshnessWitness witness) {
    if (request == null || binding == null || witness == null
        || request.tenantId() != binding.tenantId() || !request.secretRef().equals(binding.secretRef()))
      return unavailable();
    return new Current(binding, witness);
  }
  static Result missing() { return new Missing(); }
  static Result unavailable() { return new Unavailable(); }
}
