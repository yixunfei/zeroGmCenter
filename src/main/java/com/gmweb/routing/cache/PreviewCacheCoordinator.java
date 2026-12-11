package com.gmweb.routing.cache;

import com.gmweb.routing.cache.PreviewCacheValueCodec.OutcomeKind;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * H07-PREVIEW-CACHE-COORDINATOR: bounded in-process cache coordination core for the preview
 * cache (approved design H07-PREVIEW-CACHE-DESIGN-r9 §5.3–§5.5). This slice is deliberately
 * NOT wired into any query chain: no Spring wiring, no background threads, no new
 * configuration management surface, no prepare/authorization/source-read/mapping/freeze/
 * response projection, and the cache itself stays disabled for users.
 *
 * <p>Single {@code metaLock} discipline (R9 §5.3.1): one monitor serializes every metadata
 * action — store reads/writes and LRU ordering, joinableByKey registration/removal,
 * activeSlots accounting, Slot terminal transitions with their published result or original
 * cause, waiter live-set membership and every waiter token localPhase decision. The lock
 * body only holds short bounded metadata; latch {@code await}/{@code countDown}, business
 * callbacks, freeze/toResponse and all I/O happen outside the lock. No external callback
 * ever runs inside the lock.
 *
 * <p>Caller obligations (future orchestration slice, R9 §2.2): the caller owns frames
 * A/E/F (prepare, evidence capture and three-way comparison), the HIT and waiter frame-B
 * recheck outside the lock, the actual source read, and the {@code finally} release of
 * every acquired registration. A leader must call {@link #decideSuccess} or
 * {@link #decideFailure} exactly once in spirit and then {@link #finallyRelease} in a
 * {@code finally} block on normal, exceptional and interrupted exits. A waiter must call
 * {@link #releaseWaiter} in a {@code finally} block on all seven exits (success, frame-B
 * failure, source failure, invalidation, timeout, interruption, cancellation). BYPASS
 * registrations own nothing. This class provides composable primitives only; it never
 * pretends those business steps are already connected.
 *
 * <p>Capacity and time bounds (R9 §5.4, narrowing-only): store at most 256 entries,
 * TTL default 60s (allowed 1–3600s), activeSlots at most 64, at most 32 live waiters per
 * Slot, waiter wait default 5000ms (allowed 100–60000ms). BYPASS (J2/J4) registers and
 * stores nothing and is not a service-wide source-read concurrency cap. No persistent
 * generation registry or unbounded auxiliary collection exists.
 *
 * <p>Keys carry only their digest (see {@link PreviewCacheKey}); tenant ownership is
 * stored separately on every store entry and every Slot and is verified on lookup and on
 * eviction/invalidation. Incomplete inputs are rejected explicitly
 * (NullPointerException/IllegalArgumentException). Nothing is logged; no plaintext value
 * is ever attached to a result, cause or string representation.
 */
public final class PreviewCacheCoordinator {

  /** Hard bounds (R9 §5.4); configuration may only narrow them. */
  public static final int HARD_STORE_CAPACITY = 256;
  public static final int HARD_MAX_ACTIVE_SLOTS = 64;
  public static final int HARD_MAX_WAITERS_PER_SLOT = 32;
  public static final int DEFAULT_TTL_SECONDS = 60;
  public static final int MIN_TTL_SECONDS = 1;
  public static final int MAX_TTL_SECONDS = 3600;
  public static final long DEFAULT_AWAIT_MS = 5_000L;
  public static final long MIN_AWAIT_MS = 100L;
  public static final long MAX_AWAIT_MS = 60_000L;

  /**
   * Narrowing-only capacity/time configuration. Every bound must stay within the hard
   * production limits; anything wider (or non-positive) is rejected.
   */
  public record Settings(int storeCapacity, int ttlSeconds, int maxActiveSlots,
      int maxWaitersPerSlot, long defaultAwaitMs) {
    public Settings {
      if (storeCapacity < 1 || storeCapacity > HARD_STORE_CAPACITY) {
        throw new IllegalArgumentException("store 容量只能在 1–" + HARD_STORE_CAPACITY + " 内收窄");
      }
      if (ttlSeconds < MIN_TTL_SECONDS || ttlSeconds > MAX_TTL_SECONDS) {
        throw new IllegalArgumentException(
            "TTL 只能在 " + MIN_TTL_SECONDS + "–" + MAX_TTL_SECONDS + " 秒内取值");
      }
      if (maxActiveSlots < 1 || maxActiveSlots > HARD_MAX_ACTIVE_SLOTS) {
        throw new IllegalArgumentException("activeSlots 上限只能在 1–" + HARD_MAX_ACTIVE_SLOTS + " 内收窄");
      }
      if (maxWaitersPerSlot < 1 || maxWaitersPerSlot > HARD_MAX_WAITERS_PER_SLOT) {
        throw new IllegalArgumentException("每 Slot 存活 waiter 上限只能在 1–" + HARD_MAX_WAITERS_PER_SLOT + " 内收窄");
      }
      if (defaultAwaitMs < MIN_AWAIT_MS || defaultAwaitMs > MAX_AWAIT_MS) {
        throw new IllegalArgumentException("waiter 等待时长只能在 " + MIN_AWAIT_MS + "–" + MAX_AWAIT_MS + "ms 内取值");
      }
    }

    /** Production defaults: 256 entries, 60s TTL, 64 active slots, 32 waiters per slot, 5000ms wait. */
    public static Settings defaults() {
      return new Settings(HARD_STORE_CAPACITY, DEFAULT_TTL_SECONDS, HARD_MAX_ACTIVE_SLOTS,
          HARD_MAX_WAITERS_PER_SLOT, DEFAULT_AWAIT_MS);
    }
  }

  /** Slot terminal state (R9 §5.3.5): PENDING moves exactly once to one terminal state. */
  enum SlotState { PENDING, SUCCESS, FAILURE, INVALIDATED }

  /** Waiter local phase (R9 §5.3.4): one-way, mutually exclusive, never revives. */
  enum LocalPhase { WAITING, CANCELLED, TIMED_OUT, DELIVERED }

  /** Registration role returned by {@link #registerOrJoin} (R9 §5.3.3 J1–J4). */
  public enum Role { LEADER, WAITER, BYPASS_CAPACITY }

  /**
   * Registration outcome. LEADER carries the new Slot and no token; WAITER carries the
   * joined Slot and the caller's private token; BYPASS_CAPACITY carries neither and
   * registers/stores nothing — the caller runs its own A/E/F chain and source read.
   */
  public record Registration(Role role, Slot slot, WaiterToken token) {
    public Registration {
      Objects.requireNonNull(role, "role is required");
      if (role == Role.LEADER && (slot == null || token != null)) {
        throw new IllegalArgumentException("LEADER 必须携带 Slot 且无 waiter token");
      }
      if (role == Role.WAITER && (slot == null || token == null)) {
        throw new IllegalArgumentException("WAITER 必须携带 Slot 与私有 token");
      }
      if (role == Role.BYPASS_CAPACITY && (slot != null || token != null)) {
        throw new IllegalArgumentException("BYPASS 不注册任何 Slot 或 token");
      }
    }
  }

  /** Outcome kind of {@link #awaitDecision}; causes and payloads stay on the outcome object. */
  public enum AwaitKind {
    /** Slot SUCCESS: the frozen payload is a candidate only — frame-B recheck and commitDelivery still required. */
    SUCCESS_CANDIDATE,
    /** Slot FAILURE: the original leader cause is passed through unchanged. */
    FAILURE,
    /** Slot INVALIDATED: the fixed invalidation cause; no retry, takeover or re-read. */
    INVALIDATED,
    /** Local timeout fixed as TIMED_OUT inside the lock (await=false is never judged on the boolean alone). */
    TIMED_OUT,
    /** Local cancellation was accepted before the decision lock was taken, on both true and false wakes. */
    CANCELLED,
    /** InterruptedException: the interrupt flag was restored; never re-reported as cancellation. */
    INTERRUPTED,
    /** Repeated misuse after DELIVERED: idempotent, produces no new candidate. */
    ALREADY_DELIVERED,
    /** Defensive failure: woken while the Slot is still PENDING; never masquerades as another reason. */
    DEFENSIVE_FAILURE
  }

  /**
   * Result of {@link #awaitDecision}; exactly one kind, plus the bound publication or the
   * cause when applicable. SUCCESS_CANDIDATE carries the complete evidence-bound publication
   * (payload, stamp, S_F, key, tenant, subject) — never a bare payload.
   */
  public static final class AwaitOutcome {
    private final AwaitKind kind;
    private final PreviewCachePublication publication;
    private final Throwable cause;

    private AwaitOutcome(AwaitKind kind, PreviewCachePublication publication, Throwable cause) {
      this.kind = kind;
      this.publication = publication;
      this.cause = cause;
    }

    public AwaitKind kind() { return kind; }

    /**
     * The evidence-bound shared publication for SUCCESS_CANDIDATE only; null otherwise.
     * It is a candidate, never a delivery: the caller's own frame-B recheck and
     * {@link #commitDelivery} still gate any output.
     */
    public PreviewCachePublication publication() { return publication; }

    /** Original cause for FAILURE, fixed cause for INVALIDATED/DEFENSIVE_FAILURE; null otherwise. */
    public Throwable cause() { return cause; }
  }

  /** Result of {@link #commitDelivery}; cancellation/timeout never revive into a delivery. */
  public enum CommitOutcome {
    /** WAITING → DELIVERED: the delivery linearization point; the caller may project and return. */
    COMMITTED,
    /** Already DELIVERED: idempotent, no repeated projection. */
    ALREADY_DELIVERED,
    /** Cancellation was accepted first: delivery refused, cancellation stands. */
    REJECTED_CANCELLED,
    /** Timeout was fixed first: delivery refused, timeout stands. */
    REJECTED_TIMED_OUT,
    /** Token already released in finally: nothing committed, the caller must not output. */
    TOKEN_RELEASED
  }

  /** Fixed cause for outcome O3: the payload held an out-of-domain value. Never carries the foreign object. */
  public static final class OutOfDomainPayloadException extends IllegalStateException {
    public OutOfDomainPayloadException(String message) { super(message); }
  }

  /** Fixed cause for invalidation (evict/invalidateAll). Carries no tenant or plaintext value. */
  public static final class PreviewCacheInvalidatedException extends IllegalStateException {
    public PreviewCacheInvalidatedException(String message) { super(message); }
  }

  /**
   * Opaque leader/waiter handle for one registered key. Internal state is mutated only by
   * the coordinator under the single metaLock; package-private accessors exist for tests
   * in the same package. Callers pass the instance back to coordinator operations and
   * never inspect or mutate it. Terminal state moves exactly once; published/cause are
   * fixed inside the same critical section (R9 §5.3.5).
   */
  public static final class Slot {
    private final PreviewCacheKey key; // digest only; tenant stored separately below
    private final long tenantId;
    private SlotState state = SlotState.PENDING;
    private PreviewCachePublication published;
    private Throwable failureCause;
    private long waiterSeq;
    private final Set<WaiterToken> waiters = new LinkedHashSet<>();
    private boolean released;

    private Slot(PreviewCacheKey key, long tenantId) {
      this.key = key;
      this.tenantId = tenantId;
    }

    SlotState state() { return state; }
    PreviewCachePublication published() { return published; }
    Throwable failureCause() { return failureCause; }
    long tenantId() { return tenantId; }
    PreviewCacheKey key() { return key; }
    int waiterCount() { return waiters.size(); }
    boolean released() { return released; }

    /** Digest-bearing metadata only; no plaintext values, subjects or filter content. */
    @Override
    public String toString() {
      return "PreviewCacheCoordinator.Slot[state=" + state + ", key=" + key.id() + "]";
    }
  }

  /**
   * Private waiter token (R9 §5.3.4): unique per Slot, never reused. {@code done} is a
   * one-shot wake-up signal only — it carries no cause and no result; the localPhase under
   * the metaLock is the sole cancellation/timeout/delivery verdict.
   */
  public static final class WaiterToken {
    private final long tokenId;
    private final CountDownLatch done = new CountDownLatch(1);
    private LocalPhase localPhase = LocalPhase.WAITING;

    private WaiterToken(long tokenId) { this.tokenId = tokenId; }

    long tokenId() { return tokenId; }
    LocalPhase phase() { return localPhase; }
    CountDownLatch done() { return done; }

    @Override
    public String toString() { return "PreviewCacheCoordinator.WaiterToken[id=" + tokenId + "]"; }
  }

  /**
   * Narrow internal test seam (package-private). Production wiring always uses the no-op
   * hooks: {@code beforeWakeupCountDown} runs outside the lock after a terminal decision or
   * cancellation is fixed and before the snapshotted latches are counted down;
   * {@code beforeAwaitAdjudication} runs inside awaitDecision after the latch returns and
   * before the metaLock is taken. Neither hook ever runs inside the lock.
   */
  interface TestHooks {
    void beforeWakeupCountDown();
    void beforeAwaitAdjudication();
  }

  private static final TestHooks NO_HOOKS = new TestHooks() {
    @Override public void beforeWakeupCountDown() {}
    @Override public void beforeAwaitAdjudication() {}
  };

  /**
   * Store entry: the evidence-bound publication plus explicit tenant ownership and TTL start.
   * The publication carries the frozen payload together with its stamp, S_F, key, tenant and
   * subject — the store never holds a bare payload and never keeps a side channel from key
   * to snapshot.
   */
  private static final class Entry {
    private final long tenantId;
    private final PreviewCachePublication publication;
    private final long storedAt;

    private Entry(long tenantId, PreviewCachePublication publication, long storedAt) {
      this.tenantId = tenantId;
      this.publication = publication;
      this.storedAt = storedAt;
    }
  }

  private final Object metaLock = new Object();
  /** Insertion-order map; LRU order is maintained by remove+reinsert on a true hit and on an O1 replacement write. An expired miss never touches the order. */
  private final LinkedHashMap<PreviewCacheKey, Entry> store = new LinkedHashMap<>();
  /** Only currently joinable Slots (PENDING and not invalidated); identity-compared on removal. */
  private final Map<PreviewCacheKey, Slot> joinableByKey = new HashMap<>();
  /** Counts every unfinished leader, including invalidated ones still running; never derived from a map size. */
  private int activeSlots;

  private final Settings settings;
  private final long ttlMillis;
  private final LongSupplier monotonicTimeMillis;
  private final TestHooks hooks;

  /** Production constructor: default monotonic millisecond clock (nanoTime-based). */
  public PreviewCacheCoordinator(Settings settings) {
    this(settings, () -> System.nanoTime() / 1_000_000L);
  }

  /** Constructor with an injectable monotonic millisecond clock for sleep-free boundary tests. */
  public PreviewCacheCoordinator(Settings settings, LongSupplier monotonicTimeMillis) {
    this(settings, monotonicTimeMillis, NO_HOOKS);
  }

  PreviewCacheCoordinator(Settings settings, LongSupplier monotonicTimeMillis, TestHooks hooks) {
    this.settings = Objects.requireNonNull(settings, "settings are required");
    this.ttlMillis = TimeUnit.SECONDS.toMillis(settings.ttlSeconds());
    this.monotonicTimeMillis = Objects.requireNonNull(monotonicTimeMillis, "monotonic clock is required");
    this.hooks = Objects.requireNonNull(hooks, "test hooks are required");
  }

  /**
   * Store lookup (R9 §5.3.3): a hit requires an entry for the key, the same explicit
   * tenant, and {@code now - storedAt < TTL} (half-open; exactly-at-TTL is a miss). Only a
   * true hit updates LRU order; expired entries stay physically until replaced or evicted.
   * Returns the complete evidence-bound publication (payload, stamp, S_F, key, tenant,
   * subject in one atomic carrier) or null; the caller's own frame-B recheck and response
   * projection happen outside, never a bare payload hand-off.
   */
  public PreviewCachePublication lookup(long tenant, PreviewCacheKey key) {
    Objects.requireNonNull(key, "cache key is required");
    long now = monotonicTimeMillis.getAsLong();
    synchronized (metaLock) {
      Entry entry = store.get(key);
      if (entry == null || entry.tenantId != tenant || now - entry.storedAt >= ttlMillis) {
        return null; // miss: no LRU touch
      }
      store.remove(key); // true hit: move to most-recently-used position
      store.put(key, entry);
      return entry.publication;
    }
  }

  /**
   * J1–J4 in one critical section (R9 §5.3.3): J1 join a PENDING same-key Slot with fewer
   * than 32 live waiters (same-key join outranks global capacity); J2 same-key full →
   * BYPASS without replacing the Slot; J3 no joinable Slot and activeSlots<64 → create the
   * leader and reserve its slot; J4 no joinable Slot and full 64 → BYPASS. BYPASS registers
   * and stores nothing.
   */
  public Registration registerOrJoin(long tenant, PreviewCacheKey key) {
    Objects.requireNonNull(key, "cache key is required");
    synchronized (metaLock) {
      Slot existing = joinableByKey.get(key);
      if (existing == null) return registerLeader(tenant, key);
      if (existing.state != SlotState.PENDING || existing.tenantId != tenant
          || existing.waiters.size() >= settings.maxWaitersPerSlot()) return capacityBypass();
      WaiterToken token = new WaiterToken(++existing.waiterSeq);
      existing.waiters.add(token);
      return new Registration(Role.WAITER, existing, token);
    }
  }

  /** Starts a new read, retiring the preceding publication and flight under the same lock. */
  public Registration startRefresh(long tenant, PreviewCacheKey key) {
    Objects.requireNonNull(key, "cache key is required");
    List<WaiterToken> snapshot = new ArrayList<>();
    Registration result;
    synchronized (metaLock) {
      evictUnderLock(tenant, key, snapshot);
      result = joinableByKey.containsKey(key) ? capacityBypass() : registerLeader(tenant, key);
    }
    wakeWaiters(snapshot);
    return result;
  }

  private Registration registerLeader(long tenant, PreviewCacheKey key) {
    if (activeSlots >= settings.maxActiveSlots()) return capacityBypass();
    Slot slot = new Slot(key, tenant);
    activeSlots++;
    joinableByKey.put(key, slot);
    return new Registration(Role.LEADER, slot, null);
  }

  private static Registration capacityBypass() {
    return new Registration(Role.BYPASS_CAPACITY, null, null);
  }

  /**
   * Unique terminal decision for a successful leader computation (R9 §5.3.5/§5.5), taking
   * the already-bound publication produced from the real completed outcome outside the lock.
   * Before any terminal state or store write, a publication whose tenant or key does not
   * match the Slot's own is rejected with an exception and the Slot stays PENDING — the
   * caller then closes it through decideFailure/finallyRelease as on any failure, and no
   * other Slot is touched. O1 STOREABLE → SUCCESS, the complete publication fixed on the
   * Slot, and the store write (capacity check + LRU replacement) of that same publication
   * happens atomically in the same critical section; its timestamp is sampled from the
   * external clock outside the lock and before any terminal write, so a clock failure leaves
   * the Slot PENDING for the caller's decideFailure/finally path. O2 SHARE_ONLY → SUCCESS
   * with the complete publication, never stored. O3 NOT_SHAREABLE → FAILURE with a fixed
   * cause; the foreign value is never attached. A non-PENDING Slot is rejected (false) and
   * nothing changes; the leader's own legal response is unaffected either way. Live waiter
   * tokens are snapshotted inside the lock and woken outside it.
   *
   * @return true when this call performed the transition; false when the Slot was already decided
   */
  public boolean decideSuccess(Slot slot, PreviewCachePublication publication) {
    Objects.requireNonNull(slot, "slot is required");
    Objects.requireNonNull(publication, "publication is required");
    requireConsistent(publication);
    // The external clock is sampled outside the lock and before any terminal write: a
    // throwing clock leaves the Slot PENDING, so the caller can publish the original cause
    // via decideFailure and release in finally — the error is never swallowed into a fake
    // success, and store+terminal atomicity stays inside one critical section below.
    Long storedAt = null;
    if (publication.kind() == OutcomeKind.STOREABLE) {
      storedAt = monotonicTimeMillis.getAsLong();
    }
    List<WaiterToken> snapshot;
    synchronized (metaLock) {
      if (slot.state != SlotState.PENDING) {
        return false; // already decided: terminal state and published content never change
      }
      if (publication.tenant() != slot.tenantId || !publication.key().equals(slot.key)) {
        // Binding mismatch: refuse before any terminal state or store write; the Slot stays
        // PENDING so the caller's own decideFailure/finallyRelease path closes it normally.
        throw new IllegalArgumentException("发布结果的租户或键与该 Slot 不匹配，已拒绝并保持 PENDING");
      }
      if (publication.kind() == OutcomeKind.NOT_SHAREABLE) { // O3
        slot.state = SlotState.FAILURE;
        slot.failureCause = new OutOfDomainPayloadException(
            "预览结果包含缓存值域外对象，不共享（载荷未附带）");
      } else { // O1 / O2
        slot.state = SlotState.SUCCESS;
        slot.published = publication;
        if (storedAt != null) { // O1: atomic storePut of the same bound publication
          store.remove(slot.key); // replacing an existing key makes it most-recently-used
          store.put(slot.key, new Entry(slot.tenantId, publication, storedAt));
          evictEldestWhileOverCapacity();
        }
      }
      if (joinableByKey.get(slot.key) == slot) { // identity removal: never joins again
        joinableByKey.remove(slot.key);
      }
      snapshot = List.copyOf(slot.waiters);
    }
    hooks.beforeWakeupCountDown();
    for (WaiterToken token : snapshot) {
      token.done.countDown();
    }
    return true;
  }

  /**
   * Unique terminal decision for a failed leader computation (R9 §5.3.5): the original
   * cause is passed through unchanged — a source failure is never rewritten into a timeout
   * or cancellation. A non-PENDING Slot is left untouched (a late leader exception cannot
   * override a decided terminal state). Wake-up follows the same snapshot discipline.
   *
   * @return true when this call performed the transition; false when the Slot was already decided
   */
  public boolean decideFailure(Slot slot, Throwable cause) {
    Objects.requireNonNull(slot, "slot is required");
    Objects.requireNonNull(cause, "failure cause is required");
    List<WaiterToken> snapshot;
    synchronized (metaLock) {
      if (slot.state != SlotState.PENDING) {
        return false;
      }
      slot.state = SlotState.FAILURE;
      slot.failureCause = cause;
      if (joinableByKey.get(slot.key) == slot) {
        joinableByKey.remove(slot.key);
      }
      snapshot = List.copyOf(slot.waiters);
    }
    hooks.beforeWakeupCountDown();
    for (WaiterToken token : snapshot) {
      token.done.countDown();
    }
    return true;
  }

  /**
   * Explicit single-key eviction (R9 §4.5): physically removes the store entry only when it
   * belongs to the given tenant; a PENDING same-tenant Slot is set INVALIDATED with the
   * fixed cause in the same critical section and identity-removed from joinableByKey, then
   * its live waiters are woken outside the lock. activeSlots is NOT released; other tenants
   * are unaffected; a SUCCESS/FAILURE Slot is never rewritten (success-first only loses the
   * store entry; published stays and existing waiters may still deliver after their own
   * frame-B recheck).
   *
   * @return true when an entry was removed or a Slot was invalidated
   */
  public boolean evict(long tenant, PreviewCacheKey key) {
    Objects.requireNonNull(key, "cache key is required");
    List<WaiterToken> snapshot = new ArrayList<>();
    boolean changed;
    synchronized (metaLock) {
      changed = evictUnderLock(tenant, key, snapshot);
    }
    wakeWaiters(snapshot);
    return changed;
  }

  private boolean evictUnderLock(long tenant, PreviewCacheKey key, List<WaiterToken> snapshot) {
    Entry entry = store.get(key);
    boolean removed = entry != null && entry.tenantId == tenant;
    if (removed) store.remove(key);
    Slot slot = joinableByKey.get(key);
    if (slot == null || slot.tenantId != tenant || slot.state != SlotState.PENDING) return removed;
    slot.state = SlotState.INVALIDATED;
    slot.failureCause = new PreviewCacheInvalidatedException("预览缓存条目已失效");
    joinableByKey.remove(key);
    snapshot.addAll(slot.waiters);
    return true;
  }

  private void wakeWaiters(List<WaiterToken> snapshot) {
    hooks.beforeWakeupCountDown();
    for (WaiterToken token : snapshot) {
      token.done.countDown();
    }
  }

  /**
   * Tenant-wide invalidation (R9 §4.5): physically removes every store entry of the tenant
   * and sets every PENDING Slot of the tenant INVALIDATED with the fixed cause, identity
   * removed and woken as in {@link #evict}. activeSlots stays unchanged — 64 invalidated
   * old leaders still occupy all 64 slots until each truly finishes. Other tenants'
   * entries, Slots and tokens are untouched.
   *
   * @return number of PENDING Slots invalidated (not a count of removed store entries)
   */
  public int invalidateAll(long tenant) {
    List<WaiterToken> snapshot = new ArrayList<>();
    int invalidated = 0;
    synchronized (metaLock) {
      for (Iterator<Entry> it = store.values().iterator(); it.hasNext();) {
        if (it.next().tenantId == tenant) {
          it.remove();
        }
      }
      for (Iterator<Slot> it = joinableByKey.values().iterator(); it.hasNext();) {
        Slot slot = it.next();
        if (slot.tenantId == tenant && slot.state == SlotState.PENDING) {
          slot.state = SlotState.INVALIDATED;
          slot.failureCause = new PreviewCacheInvalidatedException("预览缓存条目已失效");
          it.remove(); // identity: the iterator removes exactly this slot
          snapshot.addAll(slot.waiters);
          invalidated++;
        }
      }
    }
    hooks.beforeWakeupCountDown();
    for (WaiterToken token : snapshot) {
      token.done.countDown();
    }
    return invalidated;
  }

  /**
   * Bounded wait outside the lock plus same-lock adjudication (R9 §5.3.4): the latch is
   * awaited with {@code waitMs} (100–60000ms); InterruptedException restores the interrupt
   * flag and reports INTERRUPTED without touching the lock. True and false wakes both enter
   * the metaLock and read localPhase first: CANCELLED wins even when the countDown has not
   * happened yet or await returned false; TIMED_OUT stays timed out; DELIVERED is an
   * idempotent misuse answer with no new candidate. Only WAITING branches: false → fix
   * TIMED_OUT (the timeout linearization point, without reading the Slot); true → read the
   * Slot: SUCCESS is only a candidate (frame-B recheck and commitDelivery still required),
   * FAILURE passes the original cause through, INVALIDATED reports the fixed cause, and a
   * still-PENDING Slot is a defensive failure that masquerades as nothing else.
   */
  public AwaitOutcome awaitDecision(Slot slot, WaiterToken token, long waitMs) {
    Objects.requireNonNull(slot, "slot is required");
    Objects.requireNonNull(token, "waiter token is required");
    if (waitMs < MIN_AWAIT_MS || waitMs > MAX_AWAIT_MS) {
      throw new IllegalArgumentException(
          "waiter 等待时长只能在 " + MIN_AWAIT_MS + "–" + MAX_AWAIT_MS + "ms 内取值");
    }
    boolean woken;
    try {
      woken = token.done.await(waitMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt(); // restore the flag; the interrupt exit stays an interrupt
      return new AwaitOutcome(AwaitKind.INTERRUPTED, null, null);
    }
    hooks.beforeAwaitAdjudication();
    synchronized (metaLock) {
      switch (token.localPhase) {
        case CANCELLED:
          return new AwaitOutcome(AwaitKind.CANCELLED, null, null);
        case TIMED_OUT:
          return new AwaitOutcome(AwaitKind.TIMED_OUT, null, null);
        case DELIVERED:
          return new AwaitOutcome(AwaitKind.ALREADY_DELIVERED, null, null);
        case WAITING:
          if (!woken) {
            token.localPhase = LocalPhase.TIMED_OUT; // timeout fixed under the lock, Slot not read
            return new AwaitOutcome(AwaitKind.TIMED_OUT, null, null);
          }
          switch (slot.state) {
            case SUCCESS:
              return new AwaitOutcome(AwaitKind.SUCCESS_CANDIDATE, slot.published, null);
            case FAILURE:
              return new AwaitOutcome(AwaitKind.FAILURE, null, slot.failureCause);
            case INVALIDATED:
              return new AwaitOutcome(AwaitKind.INVALIDATED, null, slot.failureCause);
            case PENDING:
            default:
              return new AwaitOutcome(AwaitKind.DEFENSIVE_FAILURE, null,
                  new IllegalStateException("waiter 被唤醒但 Slot 仍为 PENDING（防御性失败）"));
          }
        default:
          throw new IllegalStateException("未知 waiter 本地阶段");
      }
    }
  }

  /** Bounded wait with the configured default (5000ms unless narrowed). */
  public AwaitOutcome awaitDecision(Slot slot, WaiterToken token) {
    return awaitDecision(slot, token, settings.defaultAwaitMs());
  }

  /**
   * Explicit local cancellation by the holder of the (slot, token) handle (R9 §5.3.4): only
   * a token still alive in its original Slot and still WAITING is set CANCELLED (same-lock
   * linearization); a released or already terminal token is an idempotent no-op. The token's
   * own latch is counted down outside the lock. Cancellation touches nothing else — not the
   * Slot state/published/cause, not the store, not joinableByKey, not activeSlots, not other
   * tokens, and never the leader.
   *
   * @return true when this call accepted the cancellation (WAITING → CANCELLED)
   */
  public boolean cancelWaiter(Slot slot, WaiterToken token) {
    Objects.requireNonNull(slot, "slot is required");
    Objects.requireNonNull(token, "waiter token is required");
    synchronized (metaLock) {
      if (!slot.waiters.contains(token) || token.localPhase != LocalPhase.WAITING) {
        return false;
      }
      token.localPhase = LocalPhase.CANCELLED;
    }
    hooks.beforeWakeupCountDown();
    token.done.countDown();
    return true;
  }

  /**
   * Delivery commit after the caller's own frame-B recheck passed (R9 §5.3.4): under the
   * same lock a released token commits nothing (the caller must not output), CANCELLED is
   * refused and stays cancelled, TIMED_OUT is refused and stays timed out, only WAITING
   * becomes DELIVERED (the delivery linearization point), and a repeated commit after
   * DELIVERED is idempotent without repeated projection. A frame-B failure of the caller
   * keeps its own failure — cancellation is not required to override other failures.
   */
  public CommitOutcome commitDelivery(Slot slot, WaiterToken token) {
    Objects.requireNonNull(slot, "slot is required");
    Objects.requireNonNull(token, "waiter token is required");
    synchronized (metaLock) {
      if (!slot.waiters.contains(token)) {
        return CommitOutcome.TOKEN_RELEASED;
      }
      switch (token.localPhase) {
        case WAITING:
          token.localPhase = LocalPhase.DELIVERED;
          return CommitOutcome.COMMITTED;
        case DELIVERED:
          return CommitOutcome.ALREADY_DELIVERED;
        case CANCELLED:
          return CommitOutcome.REJECTED_CANCELLED;
        case TIMED_OUT:
          return CommitOutcome.REJECTED_TIMED_OUT;
        default:
          throw new IllegalStateException("未知 waiter 本地阶段");
      }
    }
  }

  /**
   * Leader quota release (R9 §5.4): exactly once per Slot instance via the released flag —
   * activeSlots decrements once and never goes negative on repeats. The identity-conditional
   * joinableByKey removal never deletes a newer same-key Slot. The caller must invoke this
   * in a {@code finally} block on normal, exceptional and interrupted exits.
   */
  public void finallyRelease(Slot slot) {
    Objects.requireNonNull(slot, "slot is required");
    synchronized (metaLock) {
      if (!slot.released) {
        slot.released = true;
        activeSlots--;
      }
      if (joinableByKey.get(slot.key) == slot) {
        joinableByKey.remove(slot.key);
      }
    }
  }

  /**
   * Waiter release (R9 §5.3.4): idempotent removal of the caller's own token from the
   * original Slot's live set; the first call takes effect exactly once regardless of the
   * localPhase. Choosing a terminal phase never frees the seat early, and a released token
   * cannot be revived by cancel/commit or a late countDown. activeSlots is never touched.
   */
  public void releaseWaiter(Slot slot, WaiterToken token) {
    Objects.requireNonNull(slot, "slot is required");
    Objects.requireNonNull(token, "waiter token is required");
    synchronized (metaLock) {
      slot.waiters.remove(token);
    }
  }

  /** LRU replacement inside the lock: drop eldest entries until within capacity. */
  private void evictEldestWhileOverCapacity() {
    while (store.size() > settings.storeCapacity()) {
      Iterator<PreviewCacheKey> eldest = store.keySet().iterator();
      eldest.next();
      eldest.remove();
    }
  }

  /**
   * Carrier consistency guard: O1/O2 must carry the complete bound payload, O3 must not.
   * The publication is derived from a real codec classification, so this is the coordinator's
   * own defensive re-verification of the same invariant the carrier proved at construction.
   */
  private static void requireConsistent(PreviewCachePublication publication) {
    if (publication.kind() == OutcomeKind.NOT_SHAREABLE) {
      if (publication.payload() != null) {
        throw new IllegalArgumentException("O3 不允许携带任何可共享载荷");
      }
    } else {
      Objects.requireNonNull(publication.payload(), "O1/O2 必须携带完整冻结载荷");
    }
  }

  // Package-private introspection for tests in the same package (production callers never use these).

  int storeSizeForTest() {
    synchronized (metaLock) { return store.size(); }
  }

  boolean storeContainsForTest(PreviewCacheKey key) {
    synchronized (metaLock) { return store.containsKey(key); }
  }

  int activeSlotsForTest() {
    synchronized (metaLock) { return activeSlots; }
  }

  Slot joinableSlotForTest(PreviewCacheKey key) {
    synchronized (metaLock) { return joinableByKey.get(key); }
  }
}
