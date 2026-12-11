package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.owner.ApprovalOwnerRead.FreshnessWitness;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.AddressTable;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.NetworkBinding;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.NetworkRequest;

/** Local-only network approval metadata. No DNS, IP authorization or socket is performed. */
public interface ApprovalNetworkMetadataOwner {
  Result check(ApprovalOwnerRead localRead, NetworkRequest request);

  sealed interface Result permits Approved, Denied, Unavailable {}

  final class Approved implements Result {
    private final NetworkBinding binding;
    private final AddressTable table;
    private final FreshnessWitness witness;
    private Approved(NetworkBinding binding, AddressTable table, FreshnessWitness witness) {
      this.binding = binding; this.table = table; this.witness = witness;
    }
    public NetworkBinding binding() { return binding; }
    public AddressTable table() { return table; }
    public FreshnessWitness witness() { return witness; }
    @Override public String toString() { return "ApprovalNetworkMetadataOwner.Approved"; }
  }
  final class Denied implements Result {
    private Denied() {}
    public String code() { return "DENIED"; }
    @Override public String toString() { return "ApprovalNetworkMetadataOwner.Denied"; }
  }
  final class Unavailable implements Result {
    private Unavailable() {}
    public String code() { return "UNAVAILABLE"; }
    @Override public String toString() { return "ApprovalNetworkMetadataOwner.Unavailable"; }
  }

  static Result approved(NetworkRequest request, NetworkBinding binding, AddressTable table,
      FreshnessWitness witness) {
    if (request == null || binding == null || witness == null || !binding.matches(table)) return unavailable();
    if (request.tenantId() != binding.request().tenantId()) return unavailable();
    if (!request.equals(binding.request())) return denied();
    return new Approved(binding, table, witness);
  }
  static Result denied() { return new Denied(); }
  static Result unavailable() { return new Unavailable(); }
}
