package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.owner.ApprovalOwnerRead.FreshnessWitness;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.OwnershipBinding;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.OwnershipRequest;

/** Local-only metadata check; factories express data shape, never authenticated ownership. */
public interface ApprovalOwnershipMetadataOwner {
  Result check(ApprovalOwnerRead localRead, OwnershipRequest request);

  sealed interface Result permits Valid, Invalid, Unavailable {}

  final class Valid implements Result {
    private final OwnershipBinding binding;
    private final FreshnessWitness witness;
    private Valid(OwnershipBinding binding, FreshnessWitness witness) {
      this.binding = binding; this.witness = witness;
    }
    public OwnershipBinding binding() { return binding; }
    public FreshnessWitness witness() { return witness; }
    @Override public String toString() { return "ApprovalOwnershipMetadataOwner.Valid"; }
  }
  final class Invalid implements Result {
    private Invalid() {}
    public String code() { return "INVALID"; }
    @Override public String toString() { return "ApprovalOwnershipMetadataOwner.Invalid"; }
  }
  final class Unavailable implements Result {
    private Unavailable() {}
    public String code() { return "UNAVAILABLE"; }
    @Override public String toString() { return "ApprovalOwnershipMetadataOwner.Unavailable"; }
  }

  static Result valid(OwnershipRequest request, OwnershipBinding binding, FreshnessWitness witness) {
    if (request == null || binding == null || witness == null) return unavailable();
    if (request.tenantId() != binding.request().tenantId()) return unavailable();
    if (!request.equals(binding.request())) return invalid();
    return new Valid(binding, witness);
  }
  static Result invalid() { return new Invalid(); }
  static Result unavailable() { return new Unavailable(); }
}
