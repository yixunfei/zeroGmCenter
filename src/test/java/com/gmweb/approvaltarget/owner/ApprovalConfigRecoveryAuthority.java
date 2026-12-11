package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.config.ApprovalConfigDecoder;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.*;

/** Per-test, single-JVM model. It is not a credential, process registry or durable authority. */
final class ApprovalConfigRecoveryAuthority implements AutoCloseable {
  static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");
  private enum Status { STARTING, ACTIVE, INVALIDATED, FENCED, RETIRED }

  /** Full logical state; payload is immutable and floors include a removed tenant. */
  record Durable(Mark mark, ConfigPayload bytes, Map<Long, Long> floors, String history, long version) {
    Durable { floors = Map.copyOf(floors); }
    ConfigMark visible() { return mark == null ? null : new ConfigMark(mark, bytes); }
  }

  /** Test-only storage seam; implementations must compare the entire expected state atomically. */
  interface DurableBackend {
    Durable load();
    boolean compareAndSet(Durable expected, Durable next);
    default boolean commitNextAfterFence(FencePermit permit, Durable expected, Durable next) {
      throw new UnsupportedOperationException("no fenced next-generation backend");
    }
  }

  final class Boot {
    final String name;
    final String instanceId;
    final Adapter adapter;
    final ApprovalOwnerSnapshotStore store;
    final AtomicInteger nonceSequence = new AtomicInteger();
    volatile boolean repeatNonce;
    private Status status = Status.STARTING;
    private Challenge current;
    private Issued installed;
    private Boot(String name, String instanceId) {
      this.name = name;
      this.instanceId = instanceId;
      this.adapter = new Adapter(this);
      this.store = new ApprovalOwnerSnapshotStore(instanceId, name, new UnavailableAdmission(), adapter,
          ApprovalConfigRecoveryAuthority.this::now, new UnavailableHighWatermark(), adapter,
          bytes -> Arrays.fill(bytes, (byte) (repeatNonce ? 19 : nonceSequence.incrementAndGet())));
    }
    Challenge begin() {
      Challenge cycle = store.beginAuthentication(Kind.CONFIG);
      synchronized (ApprovalConfigRecoveryAuthority.this) { current = cycle; }
      return cycle;
    }
    ApprovalOwnerSnapshotStore.Read read() {
      return store.capture(Kind.CONFIG, 42, "scope-42", "source", "epoch", instanceId, name);
    }
  }

  static final class Issued {
    final Challenge cycle;
    final Root root;
    final ConfigProof proof;
    private boolean acknowledged;
    private Issued(Challenge cycle, Root root, ConfigProof proof) {
      this.cycle = cycle; this.root = root; this.proof = proof;
    }
  }
  private static final class Ack {
    private final Issued issued;
    private Ack(Issued issued) { this.issued = issued; }
  }
  /** Only authenticate can create one, and CAS consumes it while holding the authority monitor. */
  private static final class Permit {
    private final Challenge challenge;
    private final Root candidate;
    private final ConfigProof proof;
    private final Issued issued;
    private final Durable expected;
    private Permit(Challenge challenge, Root candidate, ConfigProof proof, Issued issued, Durable expected) {
      this.challenge = challenge; this.candidate = candidate; this.proof = proof;
      this.issued = issued; this.expected = expected;
    }
  }
  private record Loaded(Durable durable, ConfigMark returned) {}

  enum FenceResult { PENDING, COMMITTED, CONFLICT }
  private enum FenceState { PENDING, COMMITTED, CONFLICT, UNCERTAIN }
  record Candidate(Durable next, String parentDigest, String revision) {}
  record FrozenLease(String instanceId, String bootNonce, String leaseId, Instant notAfter,
      String timeBase, Mark oldMark, Issued issued) {}
  private record FenceReceipt(String changeId, Mark oldMark, String instanceId, String bootNonce,
      String leaseId) {}
  private static final class PendingFence {
    final String changeId;
    final Mark oldMark;
    final List<FrozenLease> inventory;
    final List<FenceReceipt> receipts = new ArrayList<>();
    FenceState state = FenceState.PENDING;
    PendingFence(String changeId, Mark oldMark, List<FrozenLease> inventory) {
      this.changeId = changeId; this.oldMark = oldMark; this.inventory = List.copyOf(inventory);
    }
  }

  /** Constructed only by the authority after coverage, then consumed once inside the JDBC transaction. */
  static final class FencePermit {
    private final ApprovalConfigRecoveryAuthority owner;
    private final PendingFence pending;
    private final Durable expected;
    private final Candidate candidate;
    private boolean consumed;
    private FencePermit(ApprovalConfigRecoveryAuthority owner, PendingFence pending,
        Durable expected, Candidate candidate) {
      this.owner = owner; this.pending = pending; this.expected = expected; this.candidate = candidate;
    }
    boolean consume(Durable actualExpected, Durable actualNext) {
      if (!Thread.holdsLock(owner) || consumed || owner.pendingFence != pending
          || pending.state != FenceState.PENDING || !expected.equals(actualExpected)
          || !candidate.next().equals(actualNext)) return false;
      consumed = true;
      return true;
    }
    String parentDigest() { return candidate.parentDigest(); }
    String revision() { return candidate.revision(); }
  }

  static final class Pause {
    private final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    void stop() {
      entered.countDown();
      try {
        if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("pause timeout");
      } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
    }
    boolean entered() throws InterruptedException { return entered.await(10, TimeUnit.SECONDS); }
    void release() { release.countDown(); }
  }

  final class Adapter implements ConfigAdmission, ConfigHighWatermark {
    private final Boot boot;
    private Loaded loaded;
    private Permit permit;
    volatile Pause beforeCas, afterCas;
    volatile boolean throwAfterCas;
    int authCalls, casCalls, commits;
    private Adapter(Boot boot) { this.boot = boot; }

    @Override public ConfigMark loadConfig() {
      synchronized (ApprovalConfigRecoveryAuthority.this) {
        if (backend != null) durable = backend.load();
        ConfigMark visible = durable.visible();
        loaded = new Loaded(durable, visible);
        permit = null;
        return visible;
      }
    }
    @Override public AdmissionMode authenticate(Challenge c, Root candidate, ConfigProof proof,
        Root continuous, ConfigMark persisted) {
      synchronized (ApprovalConfigRecoveryAuthority.this) {
        authCalls++;
        Issued issue = issuedByCycle.get(c);
        if (loaded == null || persisted != loaded.returned || boot.current != c || issue == null
            || issue.cycle != c || issue.root != candidate || issue.proof != proof
            || !boot.name.equals(c.bootNonce()) || !boot.instanceId.equals(c.instanceId())
            || c.kind() != Kind.CONFIG || terminal(issue)) throw new IllegalStateException();
        if (boot.status == Status.STARTING) {
          if (continuous != null || !oldBootsRetiredAndTerminated(boot)) throw new IllegalStateException();
        } else if (boot.status != Status.ACTIVE || continuous == null
            || !mark(continuous).equals(mark(candidate))
            || !continuous.configPayload().equals(candidate.configPayload())) throw new IllegalStateException();
        Durable baseline = loaded.durable;
        if (baseline.mark != null && (!baseline.mark.equals(mark(candidate))
            || !baseline.bytes.equals(candidate.configPayload()))) throw new IllegalStateException();
        permit = new Permit(c, candidate, proof, issue, baseline);
        return boot.status == Status.ACTIVE ? AdmissionMode.CONTINUOUS : AdmissionMode.BOOTSTRAP;
      }
    }
    @Override public boolean compareAndAdvanceConfig(ConfigMark expected, ConfigMark next) {
      Pause before = beforeCas;
      if (before != null) before.stop();
      boolean success;
      synchronized (ApprovalConfigRecoveryAuthority.this) {
        casCalls++;
        Permit p = permit;
        Loaded l = loaded;
        permit = null; loaded = null; // one shot, including rejection
        success = p != null && l != null && expected == l.returned && p.expected.equals(l.durable)
            && p.expected.equals(durable) && p.challenge == boot.current
            && p.issued == issuedByCycle.get(p.challenge) && p.candidate == p.issued.root
            && p.proof == p.issued.proof && !terminal(p.issued)
            && (boot.status == Status.STARTING || boot.status == Status.ACTIVE)
            && next.equals(new ConfigMark(mark(p.candidate), p.candidate.configPayload()));
        if (success && boot.status == Status.STARTING) success = oldBootsRetiredAndTerminated(boot);
        if (success) {
          Durable replacement = durable.mark == null
              ? new Durable(next.mark(), next.semanticPayload(), Map.of(42L, 1L, 99L, 7L), "history-1", 1)
              : durable;
          if (backend != null) success = backend.compareAndSet(p.expected, replacement);
          if (success) {
            durable = replacement;
            commits++;
          }
        }
      }
      Pause after = afterCas;
      if (success && after != null) after.stop();
      if (success && throwAfterCas) throw new IllegalStateException("simulated response failure");
      return success;
    }
  }

  private final List<Boot> boots = new ArrayList<>();
  private final List<Issued> issued = new ArrayList<>();
  private final Map<Challenge, Issued> issuedByCycle = new IdentityHashMap<>();
  private final DurableBackend backend;
  // Controlled clock steps occur between Store publication and its model bookkeeping.
  private final Object publicationClockStep = new Object();
  private Durable durable = new Durable(null, null, Map.of(), "empty", 0);
  private Bounds time = new Bounds(BASE, BASE, 1, "trusted");
  private Instant sourceLower = BASE;
  private String sourceTimeBase = "trusted";
  private PendingFence pendingFence;
  private int nextLease;

  ApprovalConfigRecoveryAuthority() { this(null); }
  ApprovalConfigRecoveryAuthority(DurableBackend backend) { this.backend = backend; }

  synchronized Boot start() {
    return start("instance");
  }
  synchronized Boot start(String instanceId) {
    if (instanceId == null || instanceId.isBlank()) throw new IllegalArgumentException("instanceId");
    Boot boot = new Boot("boot-" + (boots.size() + 1), instanceId);
    boots.add(boot);
    return boot;
  }
  synchronized Issued issue(Boot boot, Challenge cycle, int until, byte[] bytes) {
    invalidateExpiredInstalledLease(boot);
    // The pending barrier and issuance share this monitor; reject before allocating any lease.
    if (pendingFence != null) throw new IllegalStateException("source issuance fenced");
    if (!boots.contains(boot) || (boot.status != Status.STARTING && boot.status != Status.ACTIVE)
        || boot.current != cycle || issuedByCycle.containsKey(cycle)) throw new IllegalStateException();
    var input = ConfigInput.boundedCopy(bytes, new byte[] {1});
    var decoded = ApprovalConfigDecoder.decode(bytes).tenants().get(42L);
    long generation = durable.mark == null ? 1 : durable.mark.generation();
    String digest = durable.mark == null ? "d1" : durable.mark.digest();
    Root root = new Root(Kind.CONFIG, "source", "epoch", generation, digest, generation == 1 ? null : "d1",
        Map.of(42L, new Scope(decoded.scopeId(), Map.of(), decoded.fact())), Map.of(),
        new Lease("lease-" + (++nextLease), boot.instanceId, boot.name, "trusted", BASE, BASE.plusSeconds(until)),
        input.payload());
    Issued entry = new Issued(cycle, root, input.proof());
    issued.add(entry); issuedByCycle.put(cycle, entry);
    return entry;
  }
  Issued issue(Boot boot, Challenge cycle, int until) { return issue(boot, cycle, until, payload(false)); }
  synchronized Issued issueCurrent(Boot boot, Challenge cycle, int until) {
    return issue(boot, cycle, until, durable.bytes == null ? payload(false) : durable.bytes.bytesCopy());
  }
  void publish(Boot boot, Issued issue) {
    publishAs(boot, issue.cycle, issue.root, issue.proof);
  }
  void publishAs(Boot boot, Challenge cycle, Root root, ConfigProof proof) {
    synchronized (publicationClockStep) {
      try {
        boot.store.publishConfig(cycle, root, proof);
      } catch (RuntimeException failure) {
        synchronized (this) {
          if (boot.current == cycle && (boot.status == Status.STARTING || boot.status == Status.ACTIVE))
            boot.status = Status.INVALIDATED;
        }
        throw failure;
      }
      synchronized (this) {
        if (boot.status == Status.STARTING || boot.status == Status.ACTIVE) {
          Issued installed = issuedByCycle.get(cycle);
          if (installed == null || installed.root != root || installed.proof != proof) throw new AssertionError();
          boot.installed = installed;
          boot.status = Status.ACTIVE;
          invalidateExpiredInstalledLease(boot);
        }
      }
    }
  }
  void fence(Boot boot) {
    boot.store.fence(Kind.CONFIG);
    synchronized (this) { if (boot.status != Status.RETIRED) boot.status = Status.FENCED; }
  }
  void disconnect(Boot boot) {
    boot.store.disconnected(Kind.CONFIG);
    synchronized (this) { if (boot.status != Status.RETIRED) boot.status = Status.FENCED; }
  }
  void retire(Boot boot) {
    fence(boot);
    boot.store.close();
    synchronized (this) { boot.status = Status.RETIRED; }
  }
  synchronized Object ackFor(Issued issue) {
    Boot boot = bootFor(issue);
    if (boot.status != Status.FENCED && boot.status != Status.RETIRED) throw new IllegalStateException();
    return new Ack(issue);
  }
  synchronized boolean acknowledge(Issued issue, Object receipt) {
    if (!(receipt instanceof Ack ack) || ack.issued != issue || !issued.contains(issue)) return false;
    Boot boot = bootFor(issue);
    if (boot.status != Status.FENCED && boot.status != Status.RETIRED) return false;
    issue.acknowledged = true; return true;
  }
  synchronized void ackAll(Boot boot) {
    for (Issued entry : issued) if (entry.root.lease().bootNonce().equals(boot.name)) {
      if (!acknowledge(entry, ackFor(entry))) throw new AssertionError();
    }
  }
  synchronized int issuedCount() { return issued.size(); }
  synchronized boolean ended(Issued issue) { return terminal(issue); }
  synchronized Durable durable() { return durable; }
  synchronized void unknownSourceTime() { sourceLower = null; }
  void setTime(int second) {
    synchronized (publicationClockStep) {
      synchronized (this) {
        Instant instant = BASE.plusSeconds(second);
        time = new Bounds(instant, instant, time.tick() + 1, "trusted");
        sourceLower = instant; sourceTimeBase = "trusted";
        for (Boot boot : boots) invalidateExpiredInstalledLease(boot);
      }
    }
  }
  private void invalidateExpiredInstalledLease(Boot boot) {
    if (boot.status == Status.ACTIVE && boot.installed != null
        && !time.upper().isBefore(boot.installed.root.lease().notAfter())) boot.status = Status.INVALIDATED;
  }
  private synchronized Bounds now() { return time; }

  synchronized List<FrozenLease> beginFence(String changeId, Mark oldMark) {
    if (pendingFence != null || changeId == null || changeId.isBlank() || oldMark == null
        || !oldMark.equals(durable.mark())) throw new IllegalStateException("invalid fence baseline");
    List<FrozenLease> inventory = issued.stream().filter(i -> mark(i.root).equals(oldMark)).map(i -> {
      Lease lease = i.root.lease();
      return new FrozenLease(lease.instanceId(), lease.bootNonce(), lease.leaseId(), lease.notAfter(),
          lease.timeBase(), oldMark, i);
    }).toList();
    if (inventory.isEmpty()) throw new IllegalStateException("empty fence inventory");
    pendingFence = new PendingFence(changeId, oldMark, inventory);
    return pendingFence.inventory;
  }

  void fenceAndAck(String changeId, Issued entry) {
    PendingFence observed;
    FrozenLease frozen;
    Boot boot;
    synchronized (this) {
      observed = requirePending(changeId);
      frozen = observed.inventory.stream().filter(item -> item.issued() == entry).findFirst().orElseThrow();
      if (hasReceipt(observed, frozen)) throw new IllegalStateException("receipt already registered");
      boot = bootFor(entry);
    }
    // Store takes its own lock. A notification or old unbound Ack is not a fence receipt.
    boot.store.fence(Kind.CONFIG);
    synchronized (this) {
      if (requirePending(changeId) != observed || !observed.inventory.contains(frozen)
          || hasReceipt(observed, frozen) || bootFor(entry) != boot
          || !Objects.equals(mark(entry.root), frozen.oldMark())) throw new IllegalStateException("stale fence");
      if (boot.status != Status.RETIRED) boot.status = Status.FENCED;
      FenceReceipt receipt = new FenceReceipt(changeId, frozen.oldMark(), frozen.instanceId(),
          frozen.bootNonce(), frozen.leaseId());
      if (!matches(observed, frozen, receipt)) throw new IllegalStateException("invalid receipt");
      observed.receipts.add(receipt);
    }
  }

  synchronized boolean hasFenceAck(String changeId, Issued entry) {
    PendingFence p = requirePending(changeId);
    return p.inventory.stream().filter(item -> item.issued() == entry).anyMatch(item -> hasReceipt(p, item));
  }

  synchronized FenceResult tryCommit(String changeId, Durable expected, Candidate candidate) {
    PendingFence p = requirePending(changeId);
    // Completeness follows from the shared monitor; check it again before authorizing the CAS.
    boolean complete = issued.stream().filter(i -> mark(i.root).equals(p.oldMark))
        .allMatch(i -> p.inventory.stream().anyMatch(item -> item.issued() == i));
    if (!complete || p.inventory.stream().anyMatch(item -> !covered(p, item))) return FenceResult.PENDING;
    if (expected == null || !expected.equals(durable) || !Objects.equals(expected.mark(), p.oldMark)) {
      p.state = FenceState.CONFLICT;
      return FenceResult.CONFLICT;
    }
    if (backend == null || candidate == null || candidate.next() == null)
      throw new IllegalStateException("missing fenced backend or candidate");
    FencePermit permit = new FencePermit(this, p, expected, candidate);
    try {
      if (!backend.commitNextAfterFence(permit, expected, candidate.next())) {
        p.state = FenceState.CONFLICT;
        return FenceResult.CONFLICT;
      }
      durable = candidate.next();
      p.state = FenceState.COMMITTED;
      return FenceResult.COMMITTED;
    } catch (RuntimeException | Error failure) {
      // Commit outcome can be unknown; never restore old D or resume issuance.
      p.state = FenceState.UNCERTAIN;
      throw failure;
    }
  }

  private PendingFence requirePending(String changeId) {
    if (pendingFence == null || pendingFence.state != FenceState.PENDING
        || !Objects.equals(changeId, pendingFence.changeId)) throw new IllegalStateException("not pending");
    return pendingFence;
  }
  private boolean covered(PendingFence p, FrozenLease item) {
    return hasReceipt(p, item) || (sourceLower != null && sourceTimeBase != null && item.timeBase() != null
        && sourceTimeBase.equals(item.timeBase()) && item.notAfter() != null
        && !sourceLower.isBefore(item.notAfter()));
  }
  private static boolean hasReceipt(PendingFence p, FrozenLease item) {
    return p.receipts.stream().anyMatch(receipt -> matches(p, item, receipt));
  }
  private static boolean matches(PendingFence p, FrozenLease item, FenceReceipt receipt) {
    return Objects.equals(p.changeId, receipt.changeId()) && Objects.equals(p.oldMark, receipt.oldMark())
        && Objects.equals(item.oldMark(), receipt.oldMark()) && Objects.equals(item.instanceId(), receipt.instanceId())
        && Objects.equals(item.bootNonce(), receipt.bootNonce()) && Objects.equals(item.leaseId(), receipt.leaseId());
  }
  private boolean terminal(Issued issue) {
    return issue.acknowledged || (sourceLower != null && !sourceLower.isBefore(issue.root.lease().notAfter()));
  }
  private Boot bootFor(Issued issue) {
    return boots.stream().filter(b -> b.name.equals(issue.root.lease().bootNonce())).findFirst().orElseThrow();
  }
  private boolean oldBootsRetiredAndTerminated(Boot current) {
    for (Boot other : boots) if (other != current && other.status != Status.RETIRED) return false;
    for (Issued entry : issued) if (!entry.root.lease().bootNonce().equals(current.name) && !terminal(entry)) return false;
    return true;
  }
  synchronized void changeHiddenBaseline(int component) {
    durable = switch (component) {
      case 0 -> new Durable(durable.mark, durable.bytes, durable.floors, durable.history, durable.version + 1);
      case 1 -> new Durable(durable.mark, durable.bytes, Map.of(42L, 2L, 99L, 8L), durable.history, durable.version);
      case 2 -> new Durable(durable.mark, durable.bytes, durable.floors, "history-advanced", durable.version);
      default -> throw new IllegalArgumentException();
    };
  }
  synchronized void advanceExternal() {
    if (issued.stream().anyMatch(entry -> !terminal(entry))) throw new IllegalStateException();
    advanceDurable();
  }
  /** Deliberate ordering fault, to isolate the CAS comparison from local fencing. */
  synchronized void forceCompetingAdvance() { advanceDurable(); }
  private void advanceDurable() {
    Mark next = new Mark("source", "epoch", 2, "d2", Map.of(42L, "scope-42"));
    durable = new Durable(next, ConfigPayload.boundedCopy(payload(true)), Map.of(42L, 2L, 99L, 8L),
        "history-2", durable.version + 1);
  }
  static Mark mark(Root root) {
    return new Mark(root.sourceId(), root.epoch(), root.generation(), root.digest(), Map.of(42L, "scope-42"));
  }
  static byte[] payload(boolean alternate) {
    try {
      var bytes = new ByteArrayOutputStream(); var out = new DataOutputStream(bytes);
      out.writeBytes("GMC1"); out.writeInt(1); out.writeLong(42); write(out, "scope-42");
      out.writeByte(1); out.writeByte(0); out.writeInt(0);
      write(out, "schemaVersion: 1\ntenants: {}\n" + (alternate ? "\n" : ""));
      out.flush(); return bytes.toByteArray();
    } catch (IOException impossible) { throw new AssertionError(impossible); }
  }
  private static void write(DataOutputStream out, String value) throws IOException {
    byte[] encoded = value.getBytes(StandardCharsets.UTF_8); out.writeInt(encoded.length); out.write(encoded);
  }
  @Override public void close() { for (Boot boot : boots) boot.store.close(); }
}
