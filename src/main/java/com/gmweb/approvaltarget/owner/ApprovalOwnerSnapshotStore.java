package com.gmweb.approvaltarget.owner;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.TenantFact;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.*;

/** Local kernel only. Not registered as an owner, controller or production capability. */
public final class ApprovalOwnerSnapshotStore implements AutoCloseable {
  private final Object state = new Object(), writer = new Object();
  private final Map<Kind, Slot> slots = new EnumMap<>(Kind.class);
  private final String instanceId, bootNonce;
  private final Admission admission;
  private final ConfigAdmission configAdmission;
  private final Clock clock;
  private final HighWatermark highWatermark;
  private final ConfigHighWatermark configHighWatermark;
  private final Consumer<byte[]> nonceSource;
  private Bounds lastTime;
  private boolean closed;
  private int activeReads;

  /** Production default has no usable authentication, time or persistence. */
  public ApprovalOwnerSnapshotStore() {
    this("unregistered", java.util.UUID.randomUUID().toString(), new UnavailableAdmission(),
        new UnavailableClock(), new UnavailableHighWatermark());
  }
  /** Restricted assembly seam. Valid adapters currently exist ONLY in test sources. */
  ApprovalOwnerSnapshotStore(String instanceId, String bootNonce, Admission admission,
      Clock clock, HighWatermark highWatermark) {
    this(instanceId, bootNonce, admission, new UnavailableConfigAdmission(), clock, highWatermark,
        new UnavailableConfigHighWatermark());
  }
  /** Restricted CONFIG adapters must authenticate and persist the complete scope atomically. */
  ApprovalOwnerSnapshotStore(String instanceId, String bootNonce, Admission admission,
      ConfigAdmission configAdmission, Clock clock, HighWatermark highWatermark,
      ConfigHighWatermark configHighWatermark) {
    this(instanceId, bootNonce, admission, configAdmission, clock, highWatermark,
        configHighWatermark, bytes -> new SecureRandom().nextBytes(bytes));
  }
  /** Package-only deterministic/failing source for local component tests. */
  ApprovalOwnerSnapshotStore(String instanceId, String bootNonce, Admission admission,
      ConfigAdmission configAdmission, Clock clock, HighWatermark highWatermark,
      ConfigHighWatermark configHighWatermark, Consumer<byte[]> nonceSource) {
    this.instanceId = OwnerInput.text(instanceId, 512); this.bootNonce = OwnerInput.text(bootNonce, 512);
    this.admission = OwnerInput.required(admission); this.clock = OwnerInput.required(clock);
    this.highWatermark = OwnerInput.required(highWatermark);
    this.configAdmission = OwnerInput.required(configAdmission);
    this.configHighWatermark = OwnerInput.required(configHighWatermark);
    this.nonceSource = OwnerInput.required(nonceSource);
    for (Kind k : Kind.values()) slots.put(k, new Slot());
  }
  /** Reserve under the state lock, but never hold it while a random provider is running. */
  public Challenge beginAuthentication(Kind kind) {
    Slot slot;
    Object preparing = new Object();
    synchronized (state) {
      if (closed || kind == null) throw unavailable();
      slot = slots.get(kind);
      slot.cycle = null;
      slot.preparing = preparing;
    }
    try {
      byte[] random = new byte[32];
      nonceSource.accept(random);
      String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
      Challenge cycle = Challenge.create(kind, instanceId, bootNonce, nonce);
      synchronized (state) {
        if (closed || slot.preparing != preparing) throw unavailable();
        slot.preparing = null;
        slot.cycle = cycle;
      }
      return cycle;
    } catch (RuntimeException | Error ignored) {
      synchronized (state) { if (slot.preparing == preparing) invalidate(slot); }
      throw unavailable();
    }
  }
  /** Fail only the exact cycle still owning its slot; stale or foreign cycles have no effect. */
  public void abortAuthentication(Challenge cycle) {
    synchronized (state) {
      Slot slot = cycle == null ? null : slots.get(cycle.kind());
      if (slot != null && slot.cycle == cycle) invalidate(slot);
    }
  }
  /** validate -> durable CAS -> atomic root publication. SPI calls never hold the state lock. */
  public void publish(Challenge cycle, Root candidate) {
    publishInternal(cycle, candidate, null, false);
  }
  /** The root payload and proof must come from the same bounded ConfigInput. */
  public void publishConfig(Challenge cycle, Root candidate, ConfigProof proof) {
    publishInternal(cycle, candidate, proof, true);
  }
  private void publishInternal(Challenge cycle, Root candidate, ConfigProof proof, boolean config) {
    synchronized (writer) {
      Slot slot = null;
      try {
        Root continuous;
        boolean bootstrapEstablished;
        synchronized (state) {
          slot = requireCycle(cycle);
          if (candidate == null || candidate.kind() != cycle.kind()
              || (candidate.kind() == Kind.CONFIG) != config || (config && proof == null)) throw unavailable();
          continuous = slot.root;
          bootstrapEstablished = slot.bootstrapEstablished;
          checkLease(candidate);
          // A closed/expired baseline cannot start another continuous cycle, even without a read.
          if (continuous != null) checkPublicationTime(slot, continuous, null);
        }
        if (config) ApprovalOwnerConfigValidation.check(candidate, proof, continuous);
        ConfigMark configOld = config ? configHighWatermark.loadConfig() : null;
        Mark old = config ? (configOld == null ? null : configOld.mark()) : highWatermark.load(candidate.kind());
        AdmissionMode mode = config ? configAdmission.authenticate(cycle, candidate, proof, continuous, configOld)
            : admission.authenticate(cycle, candidate, continuous, old);
        checkOrder(candidate, continuous, old, mode, bootstrapEstablished);
        Mark next = mark(candidate);
        if (config && configOld != null && next.equals(old)
            && !candidate.configPayload().equals(configOld.semanticPayload())) throw unavailable();
        synchronized (state) { requireCycle(cycle); checkPublicationTime(slot, candidate, continuous); }
        boolean advanced = config
            ? configHighWatermark.compareAndAdvanceConfig(configOld, new ConfigMark(next, candidate.configPayload()))
            : highWatermark.compareAndAdvance(candidate.kind(), old, next);
        if (!advanced) throw unavailable();
        synchronized (state) {
          requireCycle(cycle); // fence/close while CAS was in flight cannot reopen
          checkPublicationTime(slot, candidate, continuous);
          boolean renewal = continuous != null && sameFacts(continuous, candidate);
          if (!renewal) slot.barrier = new Object();
          slot.root = candidate; // linearization point under the shared state monitor
          slot.bootstrapEstablished = true;
          slot.cycle = null;
        }
      } catch (RuntimeException ignored) {
        synchronized (state) {
          // An obsolete cycle cannot close a newer authenticated publication.
          if (slot != null && slot.cycle == cycle) invalidate(slot);
        }
        throw unavailable();
      }
    }
  }
  private Slot requireCycle(Challenge c) {
    if (closed || c == null || c.kind() == null) throw unavailable();
    Slot s = slots.get(c.kind());
    if (s.cycle != c) throw unavailable();
    return s;
  }
  private void checkLease(Root r) {
    if (!instanceId.equals(r.lease().instanceId()) || !bootNonce.equals(r.lease().bootNonce())) throw unavailable();
  }
  private static Mark mark(Root r) {
    Map<Long, String> scopes = new java.util.HashMap<>();
    r.tenants().forEach((t, s) -> scopes.put(t, s.scopeId()));
    return new Mark(r.sourceId(), r.epoch(), r.generation(), r.digest(), scopes);
  }
  private static void checkOrder(Root r, Root continuous, Mark old, AdmissionMode mode,
      boolean bootstrapEstablished) {
    // Each closed slot needs an authenticated bootstrap before any continuous admission.
    if (mode == null || (!bootstrapEstablished && mode != AdmissionMode.BOOTSTRAP)) throw unavailable();
    if (old == null) {
      if (mode != AdmissionMode.BOOTSTRAP) throw unavailable();
      return;
    }
    Mark next = mark(r);
    boolean sameDomain = old.sourceId().equals(next.sourceId()) && old.epoch().equals(next.epoch());
    if (sameDomain) {
      if (r.generation() < old.generation()) throw unavailable();
      if (r.generation() == old.generation()) {
        if (!next.equals(old)) throw unavailable();
        if (continuous != null && !sameFacts(continuous, r)) throw unavailable();
        return;
      }
    }
    boolean consecutive = sameDomain && old.generation() != Long.MAX_VALUE
        && r.generation() == old.generation() + 1 && Objects.equals(r.parentDigest(), old.digest())
        && old.scopes().equals(next.scopes());
    if (!consecutive && mode != AdmissionMode.BOOTSTRAP) throw unavailable();
  }
  private static boolean sameFacts(Root a, Root b) {
    return mark(a).equals(mark(b)) && a.tenants().equals(b.tenants())
        && a.networkTables().equals(b.networkTables()) && Objects.equals(a.configPayload(), b.configPayload());
  }
  /** Local nonblocking clock only. Clock uncertainty invalidates every slot and in-flight cycle. */
  private Bounds trustedTime() {
    try {
      Bounds now = OwnerInput.required(clock.nowBounds());
      if (lastTime != null && (now.tick() < lastTime.tick() || now.lower().isBefore(lastTime.lower())
          || now.upper().isBefore(lastTime.upper()) || !now.timeBase().equals(lastTime.timeBase()))) throw unavailable();
      lastTime = now;
      return now;
    } catch (RuntimeException ignored) {
      for (Slot slot : slots.values()) invalidate(slot);
      throw unavailable();
    }
  }
  /** Check both leases against one interval while the publishing cycle still owns the slot. */
  private void checkPublicationTime(Slot slot, Root candidate, Root continuous) {
    Bounds now = trustedTime();
    if (!validLeaseTime(candidate, now) || (continuous != null && !validLeaseTime(continuous, now))) {
      invalidate(slot);
      throw unavailable();
    }
  }
  private void checkReadTime(Slot slot, Root root) {
    if (!validLeaseTime(root, trustedTime())) {
      // An old read after a same-facts renewal cannot close a newer root or its cycle.
      if (slot.root == root) invalidate(slot);
      throw unavailable();
    }
  }
  private static boolean validLeaseTime(Root root, Bounds now) {
    Lease l = root.lease();
    return now.timeBase().equals(l.timeBase()) && !now.lower().isBefore(l.notBefore())
        && now.upper().isBefore(l.notAfter());
  }
  public Read capture(Kind kind, long tenant, String scope, String source, String epoch,
      String expectedInstance, String expectedBoot) {
    synchronized (state) {
      Slot slot = kind == null ? null : slots.get(kind);
      if (closed || slot == null || !slot.bootstrapEstablished || slot.root == null) throw unavailable();
      Root r = slot.root;
      checkReadTime(slot, r);
      Scope s = r.tenants().get(tenant);
      if (s == null || !s.scopeId().equals(scope) || !r.sourceId().equals(source) || !r.epoch().equals(epoch)
          || !instanceId.equals(expectedInstance) || !bootNonce.equals(expectedBoot) || activeReads >= 32) throw unavailable();
      activeReads++;
      return new Read(slot, r, tenant, slot.barrier);
    }
  }
  /** Return is the local barrier ACK point. No wait for reads or remote requests. */
  public void fence(Kind kind) {
    synchronized (state) { if (kind == null) throw unavailable(); invalidate(slots.get(kind)); }
  }
  public void disconnected(Kind kind) { fence(kind); }
  @Override public void close() {
    synchronized (state) {
      if (closed) return;
      closed = true;
      for (Slot s : slots.values()) invalidate(s);
    }
  }
  private static void invalidate(Slot s) {
    s.root = null; s.bootstrapEstablished = false; s.cycle = null; s.preparing = null; s.barrier = new Object();
  }
  private static OwnerSnapshotException unavailable() { return new OwnerSnapshotException(); }
  @Override public String toString() { return "ApprovalOwnerSnapshotStore"; }
  private static final class Slot {
    Root root;
    boolean bootstrapEstablished;
    Challenge cycle;
    Object preparing;
    Object barrier = new Object();
    @Override public String toString() { return "OwnerSnapshotSlot"; }
  }
  /** Copied semantic identity only; neither construction nor possession authenticates a source. */
  static final class ReadMetadata {
    private final Kind kind;
    private final long tenantId, semanticGeneration;
    private final String scopeId, sourceId, epoch, digest;

    private ReadMetadata(Root root, long tenantId) {
      this.kind = root.kind(); this.tenantId = tenantId;
      this.scopeId = root.tenants().get(tenantId).scopeId();
      this.sourceId = root.sourceId(); this.epoch = root.epoch();
      this.semanticGeneration = root.generation(); this.digest = root.digest();
    }
    Kind kind() { return kind; }
    long tenantId() { return tenantId; }
    String scopeId() { return scopeId; }
    String sourceId() { return sourceId; }
    String epoch() { return epoch; }
    long semanticGeneration() { return semanticGeneration; }
    String digest() { return digest; }
    @Override public boolean equals(Object other) {
      if (!(other instanceof ReadMetadata that)) return false;
      return kind == that.kind && tenantId == that.tenantId && semanticGeneration == that.semanticGeneration
          && scopeId.equals(that.scopeId) && sourceId.equals(that.sourceId)
          && epoch.equals(that.epoch) && digest.equals(that.digest);
    }
    @Override public int hashCode() {
      return Objects.hash(kind, tenantId, scopeId, sourceId, epoch, semanticGeneration, digest);
    }
    @Override public String toString() { return "OwnerReadMetadata"; }
  }
  /** Staged data only. The same Read must finish successfully before consumption. */
  static final class NetworkReadCopy {
    enum Presence { PRESENT, ABSENT }

    private final ReadMetadata metadata;
    private final ApprovalOwnerValues.NetworkBinding binding;
    private final ApprovalOwnerValues.AddressTable table;

    private NetworkReadCopy(ReadMetadata metadata, ApprovalOwnerValues.NetworkBinding binding,
        ApprovalOwnerValues.AddressTable table) {
      this.metadata = metadata;
      this.binding = binding;
      this.table = table;
    }

    Presence presence() { return binding == null ? Presence.ABSENT : Presence.PRESENT; }
    ReadMetadata metadata() { return metadata; }
    ApprovalOwnerValues.NetworkBinding binding() { return binding; }
    ApprovalOwnerValues.AddressTable table() { return table; }
    @Override public String toString() { return "NetworkReadCopy"; }
  }
  /** Staged immutable values from one fixed CONFIG root and tenant. */
  static final class ConfigReadCopy {
    private final TenantFact fact;
    private final ReadMetadata metadata;
    private ConfigReadCopy(TenantFact fact, ReadMetadata metadata) { this.fact = fact; this.metadata = metadata; }
    TenantFact fact() { return fact; }
    ReadMetadata metadata() { return metadata; }
    @Override public String toString() { return "ConfigReadCopy"; }
  }
  public final class Read implements ApprovalOwnerRead {
    private final Slot slot;
    private Root root;
    private final long tenant;
    private final Object barrier;
    private Witness witness;
    private boolean finished, failed, released;
    private Read(Slot slot, Root root, long tenant, Object barrier) {
      this.slot = slot; this.root = root; this.tenant = tenant; this.barrier = barrier;
      this.witness = new Witness();
    }
    private void accessible() { if (released || failed) throw unavailable(); }
    public Fact fact(String ref) {
      synchronized (state) { accessible(); OwnerInput.ref(ref); return root.tenants().get(tenant).facts().get(ref); }
    }
    /** Copy alongside facts; consume the whole result only after finishRead succeeds. */
    ReadMetadata metadata() {
      synchronized (state) { accessible(); return new ReadMetadata(root, tenant); }
    }
    ConfigReadCopy configValues() {
      synchronized (state) {
        accessible();
        if (root.kind() != Kind.CONFIG) throw unavailable();
        return new ConfigReadCopy(root.tenants().get(tenant).configFact(), new ReadMetadata(root, tenant));
      }
    }
    /** Discard the entire staged copy on failure and always close this Read in finally. */
    NetworkReadCopy networkValues(String ref) {
      synchronized (state) {
        accessible();
        if (root.kind() != Kind.NETWORK) throw unavailable();
        try {
          OwnerInput.ref(ref);
        } catch (OwnerContractException ignored) {
          throw unavailable();
        }
        Fact fact = root.tenants().get(tenant).facts().get(ref);
        ReadMetadata metadata = new ReadMetadata(root, tenant);
        if (fact == null || fact.binding() == null) return new NetworkReadCopy(metadata, null, null);
        var binding = (ApprovalOwnerValues.NetworkBinding) fact.binding();
        return new NetworkReadCopy(metadata, binding, root.networkTables().get(binding.tableRef()));
      }
    }
    @Override public FreshnessWitness witness() {
      synchronized (state) { accessible(); return witness; }
    }
    /** Successful finish is idempotent and terminal: later fences cannot retract returned values.
     * Failed finish is terminal too. close is always required, even after either outcome.
     */
    public void finishRead() {
      synchronized (state) {
        accessible();
        if (finished) return;
        try {
          if (closed || !slot.bootstrapEstablished || slot.root == null || slot.barrier != barrier) throw unavailable();
          checkLease(root); checkReadTime(slot, root);
          finished = true;
        } catch (RuntimeException ignored) { failed = true; throw unavailable(); }
      }
    }
    @Override public void close() {
      synchronized (state) {
        if (released) return;
        released = true; root = null; witness = null; activeReads--;
      }
    }
    @Override public String toString() { return "OwnerSnapshotRead"; }
  }
  private static final class Witness implements ApprovalOwnerRead.FreshnessWitness {
    @Override public String toString() { return "OwnerSnapshotWitness"; }
  }
}
