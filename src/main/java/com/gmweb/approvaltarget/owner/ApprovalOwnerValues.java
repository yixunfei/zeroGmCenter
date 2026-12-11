package com.gmweb.approvaltarget.owner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Bounded data only. Constructing a value never authenticates its source or grants access. */
public final class ApprovalOwnerValues {
  private ApprovalOwnerValues() {}

  public enum Channel {
    PRIVATE_IM, PRIVATE_WEBHOOK;
    @Override public String toString() { return "ApprovalChannel"; }
  }
  public enum OwnershipState {
    ACTIVE;
    @Override public String toString() { return "OwnershipState"; }
  }
  public enum NetworkState {
    APPROVED;
    @Override public String toString() { return "NetworkState"; }
  }
  public enum SecretState {
    ACTIVE;
    @Override public String toString() { return "SecretState"; }
  }
  public enum ExactVersionCapability {
    IMMUTABLE_EXACT;
    @Override public String toString() { return "ExactVersionCapability"; }
  }
  /** Data labels only; actual address classification and conflict handling are future work. */
  public enum AddressClass {
    GLOBAL, PRIVATE, ULA, NEVER_ALLOWED;
    @Override public String toString() { return "AddressClass"; }
  }

  public record OwnershipRequest(long tenantId, long userId, String targetRef, Channel channel,
      String canonicalEndpoint, String proofRef, String expectedVersion) {
    public OwnershipRequest {
      OwnerInput.positive(tenantId); OwnerInput.positive(userId); OwnerInput.ref(targetRef);
      OwnerInput.required(channel); OwnerInput.endpoint(canonicalEndpoint);
      OwnerInput.ref(proofRef); OwnerInput.version(expectedVersion);
    }
    @Override public String toString() { return "OwnershipRequest"; }
  }

  public record OwnershipBinding(OwnershipRequest request, String stableRecipientId,
      String identityIncarnation, String exclusiveScopeVersion, long revocationGeneration,
      OwnershipState state) {
    public OwnershipBinding {
      OwnerInput.required(request); OwnerInput.stableId(stableRecipientId);
      OwnerInput.stableId(identityIncarnation); OwnerInput.version(exclusiveScopeVersion);
      OwnerInput.positive(revocationGeneration); OwnerInput.required(state);
    }
    @Override public String toString() { return "OwnershipBinding"; }
  }

  public record NetworkRequest(long tenantId, String canonicalHost, int port,
      String policyRef, String expectedVersion) {
    public NetworkRequest {
      OwnerInput.positive(tenantId); OwnerInput.host(canonicalHost); OwnerInput.port(port);
      OwnerInput.ref(policyRef); OwnerInput.version(expectedVersion);
    }
    @Override public String toString() { return "NetworkRequest"; }
  }

  /** A canonical binary network prefix, without address classification or DNS. */
  public static final class Cidr {
    private final byte[] network;
    private final int bits;

    public Cidr(byte[] network, int bits) {
      if (network == null || (network.length != 4 && network.length != 16)
          || bits < 0 || bits > network.length * 8) throw OwnerInput.invalid();
      byte[] copy = network.clone();
      for (int bit = bits; bit < copy.length * 8; bit++) {
        if ((copy[bit / 8] & (0x80 >>> (bit % 8))) != 0) throw OwnerInput.invalid();
      }
      this.network = copy;
      this.bits = bits;
    }
    public byte[] network() { return network.clone(); }
    public int bits() { return bits; }
    int addressBytes() { return network.length; }
    private int comparePrefix(Cidr other) {
      int family = Integer.compare(network.length, other.network.length);
      if (family != 0) return family;
      int address = Arrays.compareUnsigned(network, other.network);
      return address != 0 ? address : Integer.compare(bits, other.bits);
    }
    @Override public boolean equals(Object other) {
      return other instanceof Cidr cidr && bits == cidr.bits && Arrays.equals(network, cidr.network);
    }
    @Override public int hashCode() { return 31 * Arrays.hashCode(network) + bits; }
    @Override public String toString() { return "Cidr"; }
  }

  public record AddressEntry(Cidr prefix, AddressClass classification) {
    public AddressEntry { OwnerInput.required(prefix); OwnerInput.required(classification); }
    @Override public String toString() { return "AddressEntry"; }
  }

  /** Digest is opaque bounded metadata, not a signature or evidence of authenticity. */
  public static final class AddressTable {
    private static final Comparator<AddressEntry> ORDER =
        Comparator.comparing(AddressEntry::prefix, Cidr::comparePrefix)
            .thenComparing(AddressEntry::classification);
    private final String version;
    private final byte[] digest;
    private final List<AddressEntry> prefixes;

    public AddressTable(String version, byte[] digest, List<AddressEntry> prefixes) {
      this.version = OwnerInput.version(version);
      this.digest = ApprovalOwnerValues.digest(digest);
      try {
        if (prefixes == null || prefixes.isEmpty() || prefixes.size() > 8192) throw OwnerInput.invalid();
        List<AddressEntry> copy = new ArrayList<>(prefixes.size());
        long bytes = 0;
        for (AddressEntry entry : prefixes) {
          OwnerInput.required(entry);
          bytes += entry.prefix().addressBytes() + 2; // address, prefix length and class tag
          if (copy.size() >= 8192 || bytes > 1_048_576) throw OwnerInput.invalid();
          copy.add(entry);
        }
        copy.sort(ORDER);
        for (int i = 1; i < copy.size(); i++) {
          if (copy.get(i - 1).prefix().equals(copy.get(i).prefix())) throw OwnerInput.invalid();
        }
        this.prefixes = List.copyOf(copy);
      } catch (RuntimeException ignored) {
        throw OwnerInput.invalid();
      }
    }
    public String version() { return version; }
    public byte[] digest() { return digest.clone(); }
    int digestBytes() { return digest.length; }
    public List<AddressEntry> prefixes() { return prefixes; }
    @Override public boolean equals(Object other) {
      return other instanceof AddressTable table && version.equals(table.version)
          && Arrays.equals(digest, table.digest) && prefixes.equals(table.prefixes);
    }
    @Override public int hashCode() {
      return 31 * Objects.hash(version, prefixes) + Arrays.hashCode(digest);
    }
    @Override public String toString() { return "AddressTable"; }
  }

  public static final class NetworkBinding {
    private final NetworkRequest request;
    private final List<Cidr> approvedCidrs;
    private final String tableRef;
    private final String addressTableVersion;
    private final byte[] addressTableDigest;
    private final NetworkState state;

    public NetworkBinding(NetworkRequest request, List<Cidr> approvedCidrs,
        String tableRef, String addressTableVersion, byte[] addressTableDigest, NetworkState state) {
      this.request = OwnerInput.required(request);
      this.tableRef = OwnerInput.ref(tableRef);
      try {
        if (approvedCidrs == null || approvedCidrs.size() > 64) throw OwnerInput.invalid();
        List<Cidr> copy = new ArrayList<>(approvedCidrs.size());
        for (Cidr cidr : approvedCidrs) {
          if (copy.size() >= 64) throw OwnerInput.invalid();
          copy.add(OwnerInput.required(cidr));
        }
        this.approvedCidrs = List.copyOf(copy);
      } catch (RuntimeException ignored) {
        throw OwnerInput.invalid();
      }
      this.addressTableVersion = OwnerInput.version(addressTableVersion);
      this.addressTableDigest = digest(addressTableDigest);
      this.state = OwnerInput.required(state);
    }
    public NetworkRequest request() { return request; }
    public List<Cidr> approvedCidrs() { return approvedCidrs; }
    public String tableRef() { return tableRef; }
    public String addressTableVersion() { return addressTableVersion; }
    public byte[] addressTableDigest() { return addressTableDigest.clone(); }
    int digestBytes() { return addressTableDigest.length; }
    public NetworkState state() { return state; }
    boolean matches(AddressTable table) {
      return table != null && addressTableVersion.equals(table.version)
          && Arrays.equals(addressTableDigest, table.digest);
    }
    @Override public boolean equals(Object other) {
      return other instanceof NetworkBinding binding && request.equals(binding.request)
          && approvedCidrs.equals(binding.approvedCidrs) && tableRef.equals(binding.tableRef)
          && addressTableVersion.equals(binding.addressTableVersion)
          && Arrays.equals(addressTableDigest, binding.addressTableDigest) && state == binding.state;
    }
    @Override public int hashCode() {
      return 31 * Objects.hash(request, approvedCidrs, tableRef, addressTableVersion, state)
          + Arrays.hashCode(addressTableDigest);
    }
    @Override public String toString() { return "NetworkBinding"; }
  }

  public record SecretRequest(long tenantId, String secretRef, String expectedVersion) {
    public SecretRequest {
      OwnerInput.positive(tenantId); OwnerInput.ref(secretRef); OwnerInput.version(expectedVersion);
    }
    @Override public String toString() { return "SecretRequest"; }
  }

  public record SecretBinding(long tenantId, String secretRef, String currentVersion,
      String aclVersion, SecretState state, ExactVersionCapability exactVersionCapability) {
    public SecretBinding {
      OwnerInput.positive(tenantId); OwnerInput.ref(secretRef); OwnerInput.version(currentVersion);
      OwnerInput.version(aclVersion); OwnerInput.required(state); OwnerInput.required(exactVersionCapability);
    }
    public boolean matchesExpectedVersion(SecretRequest request) {
      return request != null && tenantId == request.tenantId() && secretRef.equals(request.secretRef())
          && currentVersion.equals(request.expectedVersion());
    }
    @Override public String toString() { return "SecretBinding"; }
  }

  private static byte[] digest(byte[] value) {
    if (value == null || value.length == 0 || value.length > 64) throw OwnerInput.invalid();
    return value.clone();
  }
}
