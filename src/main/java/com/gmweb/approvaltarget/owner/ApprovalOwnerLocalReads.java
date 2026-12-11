package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.owner.ApprovalOwnerRead.FreshnessWitness;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Fact;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStore.Read;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotStore.ReadMetadata;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.ToLongFunction;

import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerValues.*;
import static com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.*;

/** Copies one local snapshot per queried owner. Registration requires an admitted full query scope. */
public final class ApprovalOwnerLocalReads {
  private static final List<Kind> ORDER = List.of(OWNERSHIP, NETWORK, SECRET);
  private static final int MAX_TARGETS = 100;
  private static final int MAX_TENANTS = 64;
  private static final Unavailable UNAVAILABLE = new Unavailable();

  private final Map<Kind, Map<Long, Registration>> registrations;

  public ApprovalOwnerLocalReads() { this(List.of()); }

  ApprovalOwnerLocalReads(List<Registration> registrations) {
    try {
      var index = new EnumMap<Kind, Map<Long, Registration>>(Kind.class);
      for (Kind kind : ORDER) index.put(kind, new HashMap<>());
      if (registrations.size() > ORDER.size() * MAX_TENANTS) throw OwnerInput.invalid();
      for (Registration registration : registrations) {
        var tenants = index.get(registration.kind());
        if (tenants.size() >= MAX_TENANTS
            || tenants.putIfAbsent(registration.tenantId(), registration) != null) throw OwnerInput.invalid();
      }
      index.replaceAll((kind, tenants) -> Map.copyOf(tenants));
      this.registrations = Map.copyOf(index);
    } catch (RuntimeException ignored) {
      throw OwnerInput.invalid();
    }
  }

  record Registration(ApprovalOwnerSnapshotStore store, Kind kind, long tenantId,
      String scopeId, String sourceId, String epoch, String instanceId, String bootNonce) {
    Registration {
      OwnerInput.required(store);
      if (!ORDER.contains(OwnerInput.required(kind))) throw OwnerInput.invalid();
      OwnerInput.positive(tenantId);
      OwnerInput.text(scopeId, 512);
      OwnerInput.version(sourceId);
      OwnerInput.version(epoch);
      OwnerInput.text(instanceId, 512);
      OwnerInput.text(bootNonce, 512);
    }
    @Override public String toString() { return "Registration"; }
  }

  public record TargetRequests(Optional<OwnershipRequest> ownership,
      Optional<NetworkRequest> network, Optional<SecretRequest> secret) {
    @Override public String toString() { return "TargetRequests"; }
  }

  public sealed interface Result permits Completed, Unavailable {}

  public static final class Completed implements Result {
    private final List<TargetCopy> targets;
    private final Map<Kind, SourceCopy> sources;

    private Completed(List<TargetCopy> targets, Map<Kind, SourceCopy> sources) {
      this.targets = List.copyOf(targets);
      this.sources = Map.copyOf(sources);
    }
    public List<TargetCopy> targets() { return targets; }
    public Map<Kind, SourceCopy> sources() { return sources; }
    @Override public String toString() { return "Completed"; }
  }

  public static final class Unavailable implements Result {
    private Unavailable() {}
    public String code() { return "OWNER_UNAVAILABLE"; }
    @Override public String toString() { return "Unavailable"; }
  }

  public static final class TargetCopy {
    private final Ownership ownership;
    private final Network network;
    private final Secret secret;
    private final OwnershipBinding ownershipBinding;
    private final NetworkBinding networkBinding;
    private final AddressTable addressTable;
    private final SecretBinding secretBinding;

    private TargetCopy(ApprovalOwnershipMetadataOwner.Result ownership,
        ApprovalNetworkMetadataOwner.Result network, ApprovalSecretMetadataOwner.Result secret) {
      this.ownership = ownership == null ? Ownership.NOT_EVALUATED
          : ownership instanceof ApprovalOwnershipMetadataOwner.Valid ? Ownership.VALID
          : ownership instanceof ApprovalOwnershipMetadataOwner.Invalid ? Ownership.INVALID : Ownership.UNAVAILABLE;
      this.network = network == null ? Network.NOT_EVALUATED
          : network instanceof ApprovalNetworkMetadataOwner.Approved ? Network.APPROVED
          : network instanceof ApprovalNetworkMetadataOwner.Denied ? Network.DENIED : Network.UNAVAILABLE;
      this.secret = secret == null ? Secret.NOT_EVALUATED
          : secret instanceof ApprovalSecretMetadataOwner.Current ? Secret.CURRENT
          : secret instanceof ApprovalSecretMetadataOwner.Missing ? Secret.MISSING : Secret.UNAVAILABLE;

      ownershipBinding = ownership instanceof ApprovalOwnershipMetadataOwner.Valid valid ? valid.binding() : null;
      networkBinding = network instanceof ApprovalNetworkMetadataOwner.Approved approved ? approved.binding() : null;
      addressTable = network instanceof ApprovalNetworkMetadataOwner.Approved approved ? approved.table() : null;
      secretBinding = secret instanceof ApprovalSecretMetadataOwner.Current current ? current.binding() : null;
    }
    public Ownership ownership() { return ownership; }
    public Network network() { return network; }
    public Secret secret() { return secret; }
    public Optional<OwnershipBinding> ownershipBinding() { return Optional.ofNullable(ownershipBinding); }
    public Optional<NetworkBinding> networkBinding() { return Optional.ofNullable(networkBinding); }
    public Optional<AddressTable> addressTable() { return Optional.ofNullable(addressTable); }
    public Optional<SecretBinding> secretBinding() { return Optional.ofNullable(secretBinding); }
    private boolean unavailable() {
      return ownership == Ownership.UNAVAILABLE || network == Network.UNAVAILABLE || secret == Secret.UNAVAILABLE;
    }
    @Override public String toString() { return "TargetCopy"; }
  }

  public static final class SourceCopy {
    private final Kind kind;
    private final long tenantId, semanticGeneration;
    private final String scopeId, sourceId, epoch, digest;

    private SourceCopy(ReadMetadata metadata) {
      kind = metadata.kind();
      tenantId = metadata.tenantId();
      scopeId = metadata.scopeId();
      sourceId = metadata.sourceId();
      epoch = metadata.epoch();
      semanticGeneration = metadata.semanticGeneration();
      digest = metadata.digest();
    }
    public Kind kind() { return kind; }
    public long tenantId() { return tenantId; }
    public String scopeId() { return scopeId; }
    public String sourceId() { return sourceId; }
    public String epoch() { return epoch; }
    public long semanticGeneration() { return semanticGeneration; }
    public String digest() { return digest; }
    @Override public String toString() { return "SourceCopy"; }
  }

  public Result read(long eventTenantId, List<TargetRequests> targets) {
    var reads = new EnumMap<Kind, LocalRead>(Kind.class);
    Result result = UNAVAILABLE;
    boolean closed = true;
    try {
      OwnerInput.positive(eventTenantId);
      var snapshot = freezeTargets(targets);
      capture(eventTenantId, snapshot, reads);
      var copies = new ArrayList<TargetCopy>(snapshot.size());
      boolean available = true;
      for (TargetRequests target : snapshot) {
        if (target == null) {
          available = false;
          continue;
        }
        TargetCopy copy = copyTarget(target, reads);
        available &= !copy.unavailable();
        copies.add(copy);
      }
      if (finish(reads) && available) {
        var sources = new EnumMap<Kind, SourceCopy>(Kind.class);
        reads.forEach((kind, local) -> sources.put(kind, new SourceCopy(local.source)));
        result = new Completed(copies, sources);
      }
    } catch (RuntimeException ignored) {
      result = UNAVAILABLE;
    } finally {
      for (int i = ORDER.size() - 1; i >= 0; i--) {
        LocalRead local = reads.get(ORDER.get(i));
        if (local == null) continue;
        try {
          local.close();
        } catch (RuntimeException ignored) {
          closed = false;
        }
      }
    }
    return closed ? result : UNAVAILABLE;
  }

  private static List<TargetRequests> freezeTargets(List<TargetRequests> targets) {
    int size = targets.size();
    if (size < 1 || size > MAX_TARGETS) throw OwnerInput.invalid();
    var snapshot = new ArrayList<TargetRequests>(size);
    for (TargetRequests target : targets) {
      if (snapshot.size() == size) throw OwnerInput.invalid();
      snapshot.add(target);
    }
    if (snapshot.size() != size) throw OwnerInput.invalid();
    return Collections.unmodifiableList(snapshot);
  }

  private void capture(long tenant, List<TargetRequests> targets, Map<Kind, LocalRead> reads) {
    for (Kind kind : ORDER) {
      Registration registration = registrations.get(kind).get(tenant);
      if (registration == null || targets.stream().noneMatch(target -> queries(target, kind, tenant))) continue;
      try {
        reads.put(kind, LocalRead.open(registration));
      } catch (RuntimeException ignored) {
        // Requests for this kind will be unavailable. Still capture the other owners.
      }
    }
  }

  private static boolean queries(TargetRequests target, Kind kind, long tenant) {
    if (target == null) return false;
    return switch (kind) {
      case OWNERSHIP -> queries(target.ownership(), tenant, OwnershipRequest::tenantId);
      case NETWORK -> queries(target.network(), tenant, NetworkRequest::tenantId);
      case SECRET -> queries(target.secret(), tenant, SecretRequest::tenantId);
      case CONFIG -> false;
    };
  }

  private static <Q> boolean queries(Optional<Q> request, long tenant, ToLongFunction<Q> tenantId) {
    return request != null && request.isPresent() && tenantId.applyAsLong(request.get()) == tenant;
  }

  private static TargetCopy copyTarget(TargetRequests target, Map<Kind, LocalRead> reads) {
    LocalRead ownership = reads.get(OWNERSHIP);
    LocalRead network = reads.get(NETWORK);
    LocalRead secret = reads.get(SECRET);
    return new TargetCopy(
        evaluate(target.ownership(), ownership, q -> ownership.check(ownership.read, q),
            ApprovalOwnershipMetadataOwner::unavailable),
        evaluate(target.network(), network, q -> network.check(network.read, q),
            ApprovalNetworkMetadataOwner::unavailable),
        evaluate(target.secret(), secret, q -> secret.metadata(secret.read, q),
            ApprovalSecretMetadataOwner::unavailable));
  }

  /** Null result is reserved for a trusted empty input. */
  private static <Q, R> R evaluate(Optional<Q> request, LocalRead local, Function<Q, R> check,
      java.util.function.Supplier<R> unavailable) {
    if (request != null && request.isEmpty()) return null;
    if (request == null || local == null) return unavailable.get();
    try {
      R result = check.apply(request.get());
      if (result instanceof ApprovalOwnershipMetadataOwner.Valid valid) local.requireWitness(valid.witness());
      if (result instanceof ApprovalNetworkMetadataOwner.Approved approved) local.requireWitness(approved.witness());
      if (result instanceof ApprovalSecretMetadataOwner.Current current) local.requireWitness(current.witness());
      return result;
    } catch (RuntimeException ignored) {
      return unavailable.get();
    }
  }

  private static boolean finish(Map<Kind, LocalRead> reads) {
    boolean finished = true;
    for (Kind kind : ORDER) {
      LocalRead local = reads.get(kind);
      if (local == null) continue;
      try {
        local.finishRead();
      } catch (RuntimeException ignored) {
        finished = false;
      }
    }
    return finished;
  }

  /** Batch-confined adapter owning exactly the concrete Read it captured. */
  static final class LocalRead implements ApprovalOwnershipMetadataOwner,
      ApprovalNetworkMetadataOwner, ApprovalSecretMetadataOwner, AutoCloseable {
    private enum Phase { COPYING, FINISHED, FAILED, CLOSED }

    private final Read read;
    private final ReadMetadata source;
    private Phase phase = Phase.COPYING;

    private LocalRead(Read read, Registration registration) {
      this.read = read;
      source = read.metadata();
      if (source.kind() != registration.kind() || source.tenantId() != registration.tenantId()
          || !source.scopeId().equals(registration.scopeId()) || !source.sourceId().equals(registration.sourceId())
          || !source.epoch().equals(registration.epoch())) throw new OwnerSnapshotException();
    }

    static LocalRead open(Registration registration) {
      Read captured = null;
      try {
        captured = registration.store().capture(registration.kind(), registration.tenantId(),
            registration.scopeId(), registration.sourceId(), registration.epoch(),
            registration.instanceId(), registration.bootNonce());
        return new LocalRead(captured, registration);
      } catch (RuntimeException ignored) {
        if (captured != null) closeAfterFailedOpen(captured);
        throw new OwnerSnapshotException();
      }
    }

    private static void closeAfterFailedOpen(Read captured) {
      try {
        captured.close();
      } catch (RuntimeException ignored) {
        // Open is already unavailable. Keep the original details inside the owner.
      }
    }

    private void checkRead(ApprovalOwnerRead supplied, Kind kind, long tenant) {
      if (supplied != read || phase != Phase.COPYING || kind != source.kind() || tenant != source.tenantId()
          || !source.equals(read.metadata())) throw new OwnerSnapshotException();
    }

    private void requireWitness(FreshnessWitness witness) {
      if (witness == null || witness != read.witness()) throw new OwnerSnapshotException();
    }

    private Object binding(String ref) {
      Fact fact = read.fact(ref);
      if (fact == null) return null;
      if (!ref.equals(fact.ref())) throw new OwnerSnapshotException();
      return fact.binding();
    }

    @Override public ApprovalOwnershipMetadataOwner.Result check(ApprovalOwnerRead supplied, OwnershipRequest q) {
      try {
        checkRead(supplied, OWNERSHIP, q.tenantId());
        Object binding = binding(q.proofRef());
        var witness = read.witness();
        if (binding == null) return ApprovalOwnershipMetadataOwner.invalid();
        if (binding instanceof OwnershipBinding value && q.proofRef().equals(value.request().proofRef()))
          return ApprovalOwnershipMetadataOwner.valid(q, value, witness);
      } catch (RuntimeException ignored) {
        // All failures use the fixed SPI variant.
      }
      return ApprovalOwnershipMetadataOwner.unavailable();
    }

    @Override public ApprovalNetworkMetadataOwner.Result check(ApprovalOwnerRead supplied, NetworkRequest q) {
      try {
        checkRead(supplied, NETWORK, q.tenantId());
        var copy = read.networkValues(q.policyRef());
        var witness = read.witness();
        if (source.equals(copy.metadata())) {
          if (copy.presence() == ApprovalOwnerSnapshotStore.NetworkReadCopy.Presence.ABSENT && copy.table() == null)
            return ApprovalNetworkMetadataOwner.denied();
          if (copy.binding() != null && q.policyRef().equals(copy.binding().request().policyRef()))
            return ApprovalNetworkMetadataOwner.approved(q, copy.binding(), copy.table(), witness);
        }
      } catch (RuntimeException ignored) {
        // All failures use the fixed SPI variant.
      }
      return ApprovalNetworkMetadataOwner.unavailable();
    }

    @Override public ApprovalSecretMetadataOwner.Result metadata(ApprovalOwnerRead supplied, SecretRequest q) {
      try {
        checkRead(supplied, SECRET, q.tenantId());
        Object binding = binding(q.secretRef());
        var witness = read.witness();
        if (binding == null) return ApprovalSecretMetadataOwner.missing();
        if (binding instanceof SecretBinding value) return ApprovalSecretMetadataOwner.current(q, value, witness);
      } catch (RuntimeException ignored) {
        // All failures use the fixed SPI variant.
      }
      return ApprovalSecretMetadataOwner.unavailable();
    }

    void finishRead() {
      if (phase == Phase.FINISHED) return;
      if (phase != Phase.COPYING) throw new OwnerSnapshotException();
      phase = Phase.FAILED;
      try {
        read.finishRead();
        phase = Phase.FINISHED;
      } catch (RuntimeException ignored) {
        throw new OwnerSnapshotException();
      }
    }

    @Override public void close() {
      if (phase == Phase.CLOSED) return;
      phase = Phase.CLOSED;
      try {
        read.close();
      } catch (RuntimeException ignored) {
        throw new OwnerSnapshotException();
      }
    }

    @Override public String toString() { return "LocalRead"; }
  }

  @Override public String toString() { return "ApprovalOwnerLocalReads"; }
}
