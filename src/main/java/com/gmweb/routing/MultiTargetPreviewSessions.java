package com.gmweb.routing;

import com.gmweb.security.TenantContext;
import com.gmweb.service.FieldPolicyService;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * H05-MULTI-TARGET-READ-CONTINUATION (R1): the repository of one live same-planId continuation session per
 * delivered preview page. An entry freezes everything the plan already decided - the plan itself, the describe
 * evidence and field sets, the frozen decisions, the shared read budget (deadline, cancellation, raw pool), the
 * dependency guard, the EXPLICIT_KEY seen-key state and the page executor's cross-page read state - so a next
 * request re-plans nothing, re-describes nothing and re-opens nothing that the plan did not already own.
 *
 * <p>Lifecycle, capacity and closing rules are all here, never in the executor: the owner pair (tenant plus actor)
 * captured at open and re-checked on every next, the CAS that makes page execution exclusive with the idle sweeper,
 * the one-shot page sequence ({@code lastPage + 1} only), the idle TTL that ends an abandoned plan with exactly one
 * {@code MULTI_TARGET_CANCELLED} terminal, and the container shutdown that does the same for every still-live
 * entry. While a page is executing the entry CAS is held: a sweep that loses the race closes nothing of that page
 * and simply skips the entry for this round, so no in-flight cursor or lease is ever touched twice.</p>
 *
 * <p>H05-CONTINUATION-RESOURCE-CLOSE-01: abandoning a live plan - idle sweep, shutdown or an expired next - closes
 * every slot of its frozen cross-page read once (cursor then lease, the executor's one shared close responsibility)
 * <em>before</em> the single CANCELLED terminal is written; a close failure is never swallowed (it surfaces to the
 * abandon caller, suppressed onto the caller-visible refusal where one exists) and an audit failure never skips the
 * closing nor produces a second terminal record.</p>
 */
@Component
public class MultiTargetPreviewSessions {
  /** Fixed capacity: a full table rejects further opens with the existing 400 request code (message 超出上限). */
  static final int MAX_SESSIONS = 16;
  /** Idle TTL test seam: package-visible so the unit slice can shrink it; production always uses ten minutes. */
  static volatile Duration idleTtl = Duration.ofMinutes(10);

  enum SessionState { LIVE, FINISHED, FAILED, CANCELLED }

  /** One frozen continuation plan. Mutable fields are touched only while the entry CAS or its writer holds. */
  static final class Entry {
    final String token;
    final String planId;
    final long datasetId;
    final int targetCount;
    final Long tenantId;
    final String actor;
    final MultiTargetContract.MultiTargetReadRequest request;
    final MultiTargetPlan.Plan plan;
    final List<MultiTargetDescribeResult.TargetEvidence> evidence;
    final List<MultiTargetFieldSets.TargetFieldSets> fieldSets;
    final Map<String, FieldPolicyService.Decision> decisions;
    final MultiTargetReadBudget budget;
    final MultiTargetDependencyGuard dependencies;
    final MultiTargetDedupKeys.State dedup;
    final int fieldsCalls;
    final int uniquenessCalls;
    final List<String> logicalOutput;
    final MultiTargetPageExecutor.SessionRead read;
    final AtomicBoolean reading = new AtomicBoolean();
    volatile SessionState state = SessionState.LIVE;
    volatile int lastPage;
    volatile long lastTouchNanos;
    /**
     * H05-CONTINUATION-RESOURCE-CLOSE-01: the shutdown request flag. Once set, {@link #beginRead} refuses new page
     * executions, so the entry can never become busy again behind a running shutdown, and the one in-flight next
     * - if any - hands the plan over: {@link #shutdown} closes it within its own lifecycle instead of leaving a
     * LIVE entry whose cursor and lease have no reclaimer.
     */
    volatile boolean shutdownRequested;
    /**
     * Signalled by {@link #endRead} after the page-execution CAS is released; re-installed under the CAS by every
     * {@link #beginRead}. A shutdown that lost the entry CAS awaits this latch, so its follow-up abandon runs after
     * the busy next really let go - no polling, no second sweep.
     */
    volatile CountDownLatch pageDone = new CountDownLatch(1);

    Entry(String token, MultiTargetPlan.Plan plan, MultiTargetContract.MultiTargetReadRequest request,
        List<MultiTargetDescribeResult.TargetEvidence> evidence, List<MultiTargetFieldSets.TargetFieldSets> fieldSets,
        Map<String, FieldPolicyService.Decision> decisions, MultiTargetReadBudget budget,
        MultiTargetDependencyGuard dependencies, MultiTargetDedupKeys.State dedup, int fieldsCalls,
        int uniquenessCalls, List<String> logicalOutput, MultiTargetPageExecutor.SessionRead read) {
      this.token = token;
      this.plan = plan;
      this.planId = plan.planId();
      this.datasetId = plan.datasetId();
      this.targetCount = plan.targets().size();
      this.request = request;
      this.evidence = evidence;
      this.fieldSets = fieldSets;
      this.decisions = decisions;
      this.budget = budget;
      this.dependencies = dependencies;
      this.dedup = dedup;
      this.fieldsCalls = fieldsCalls;
      this.uniquenessCalls = uniquenessCalls;
      this.logicalOutput = logicalOutput;
      this.read = read;
      this.tenantId = TenantContext.get();
      this.actor = TenantContext.actor();
      this.lastTouchNanos = System.nanoTime();
    }
  }

  private final MultiTargetAudit audit;
  private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
  /** Prevents a new session from racing into the repository after shutdown takes its handover snapshot. */
  private final Object lifecycleLock = new Object();
  private volatile boolean closed;
  /**
   * H05-CONTINUATION-CAPACITY-RACE-01: the atomic capacity reservation. A create first reserves one unit and only a
   * reservation within {@link #MAX_SESSIONS} may insert its entry, so the number of successful opens can never pass
   * the cap no matter how the inserts interleave; every successful removal releases exactly its one unit.
   */
  private final AtomicInteger reserved = new AtomicInteger();
  private final ScheduledExecutorService sweeper;

  MultiTargetPreviewSessions(MultiTargetAudit audit) {
    this.audit = audit;
    sweeper = Executors.newSingleThreadScheduledExecutor(runnable -> {
      Thread thread = new Thread(runnable, "multi-target-preview-sweeper");
      thread.setDaemon(true);
      return thread;
    });
    sweeper.scheduleWithFixedDelay(this::sweepQuietly, 60, 60, TimeUnit.SECONDS);
  }

  /**
   * Freezes a freshly described plan into a new live session. The capacity gate is one atomic reservation before
   * the insert, so concurrent opens at the boundary either reserve or stably refuse - never both - and a refused
   * open leaves no entry, no lease and no row query behind (the runner creates nothing before this gate passes).
   */
  Entry create(MultiTargetPlan.Plan plan, MultiTargetContract.MultiTargetReadRequest request,
      List<MultiTargetDescribeResult.TargetEvidence> evidence, List<MultiTargetFieldSets.TargetFieldSets> fieldSets,
      Map<String, FieldPolicyService.Decision> decisions, MultiTargetReadBudget budget,
      MultiTargetDependencyGuard dependencies, MultiTargetDedupKeys.State dedup, int fieldsCalls,
      int uniquenessCalls, List<String> logicalOutput, MultiTargetPageExecutor.SessionRead read) {
    synchronized (lifecycleLock) {
      if (closed) {
        throw MultiTargetRejection.of(MultiTargetRejection.Code.REQUEST_INVALID, plan.planId(), plan.targets().size(),
            MultiTargetRejection.NO_TARGET_ORDINAL);
      }
      if (reserved.incrementAndGet() > MAX_SESSIONS) {
        reserved.decrementAndGet();
        throw MultiTargetRejection.of(MultiTargetRejection.Code.REQUEST_INVALID, plan.planId(), plan.targets().size(),
            MultiTargetRejection.NO_TARGET_ORDINAL);
      }
      Entry entry = new Entry("mtps-" + UUID.randomUUID(), plan, request, evidence, fieldSets, decisions, budget,
          dependencies, dedup, fieldsCalls, uniquenessCalls, logicalOutput, read);
      entries.put(entry.token, entry);
      return entry;
    }
  }

  /** Resolves the token to one live entry; unknown or already-ended pointers are the stable 409 rejection. */
  Entry resolve(String token) {
    Entry entry = token == null ? null : entries.get(token);
    if (entry == null) {
      throw MultiTargetRejection.of(MultiTargetRejection.Code.CONTINUATION_INVALID, "", 0,
          MultiTargetRejection.NO_TARGET_ORDINAL);
    }
    if (entry.state != SessionState.LIVE) {
      remove(entry);
      throw continuationInvalid(entry);
    }
    return entry;
  }

  /** The caller identity must be the opener pair; a foreign caller is the existing 403 authorization code. */
  void checkOwner(Entry entry) {
    boolean sameTenant = Objects.equals(entry.tenantId, TenantContext.get());
    boolean sameActor = Objects.equals(entry.actor, TenantContext.actor());
    if (!sameTenant || !sameActor) {
      throw MultiTargetRejection.of(MultiTargetRejection.Code.FORBIDDEN, entry.planId, entry.targetCount,
          MultiTargetRejection.NO_TARGET_ORDINAL);
    }
  }

  /**
   * The page-execution CAS: page work and the idle sweeper are mutually exclusive on the same entry. A requested
   * shutdown refuses new executions, so behind a running shutdown the entry can release at most one in-flight page.
   */
  boolean beginRead(Entry entry) {
    synchronized (entry) {
      if (entry.state != SessionState.LIVE || entry.shutdownRequested) return false;
      if (!entry.reading.compareAndSet(false, true)) return false;
      entry.pageDone = new CountDownLatch(1);
      return true;
    }
  }

  /** Releases the page-execution CAS, then signals the latch a waiting shutdown follows. */
  void endRead(Entry entry) {
    entry.lastTouchNanos = System.nanoTime();
    entry.reading.set(false);
    entry.pageDone.countDown();
  }

  /** One-shot page order, re-checked under the CAS: live, exactly the next sequence position, not expired. */
  void requireNextPage(Entry entry, int page) {
    if (entry.state != SessionState.LIVE || page != entry.lastPage + 1) throw continuationInvalid(entry);
    if (expired(entry)) {
      MultiTargetRejection refusal = continuationInvalid(entry);
      Exception closeFailure = abandon(entry, true);
      if (closeFailure != null) refusal.addSuppressed(closeFailure);
      throw refusal;
    }
  }

  /** The page was consumed: only now does the sequence advance, before any page-level record is written. */
  void consumePage(Entry entry, int page) {
    entry.lastPage = page;
    entry.lastTouchNanos = System.nanoTime();
  }

  /** Marks the entry terminal and drops it; the caller writes the plan's own terminal record. */
  void finish(Entry entry, SessionState state) {
    entry.state = state;
    remove(entry);
  }

  /**
   * H05-CONTINUATION-RESOURCE-CLOSE-01: ends one abandoned plan. The loser of the entry CAS skips silently, so a
   * sweep never closes a page that is executing. The winner closes every slot once (cursor then lease, the shared
   * executor responsibility) <em>before</em> the single CANCELLED terminal; an audit failure propagates raw with
   * the close failure attached suppressed and is never answered by a second terminal. Returns the first resource
   * close failure, or null - the caller decides how it surfaces; this method never swallows it.
   */
  private Exception abandon(Entry entry, boolean casHeld) {
    if (!casHeld) {
      synchronized (entry) {
        if (!entry.reading.compareAndSet(false, true)) return null;
        entry.pageDone = new CountDownLatch(1);
      }
    }
    Exception closeFailure = null;
    try {
      if (entry.state != SessionState.LIVE) return null;
      closeFailure = MultiTargetPageExecutor.closeAllSlots(entry.read);
      entry.state = SessionState.CANCELLED;
      remove(entry);
      audit.terminal(MultiTargetAudit.ACTION_CANCELLED, entry.planId, entry.datasetId, entry.targetCount,
          MultiTargetRejection.NO_TARGET_ORDINAL, MultiTargetRejection.Code.CANCELLED.code(), entry.fieldsCalls,
          entry.uniquenessCalls, entry.read.leaseAttempts, entry.read.dispatches, entry.read.rowQueries,
          entry.budget.rawRows());
    } catch (RuntimeException auditFailure) {
      if (closeFailure != null) auditFailure.addSuppressed(closeFailure);
      throw auditFailure;
    } finally {
      entry.reading.set(false);
      entry.pageDone.countDown();
    }
    return closeFailure;
  }

  /** Removes one entry and releases exactly its one capacity unit; a guarded remove never double-releases. */
  private void remove(Entry entry) {
    if (entries.remove(entry.token, entry)) reserved.decrementAndGet();
  }

  private boolean expired(Entry entry) {
    return System.nanoTime() - entry.lastTouchNanos > idleTtl.toNanos();
  }

  private static MultiTargetRejection continuationInvalid(Entry entry) {
    return MultiTargetRejection.of(MultiTargetRejection.Code.CONTINUATION_INVALID, entry.planId, entry.targetCount,
        MultiTargetRejection.NO_TARGET_ORDINAL);
  }

  private void sweepQuietly() {
    try {
      sweep();
    } catch (RuntimeException ignored) {
      // The sweeper never kills the JVM: a failed round is retried on the next tick.
    }
  }

  /**
   * Idle-expiry pass: entries whose CAS is taken by a running page are skipped and collected next tick. A close
   * failure never aborts the pass for the remaining entries; the first one is rethrown at the end for the caller
   * (the scheduled sweeper keeps the JVM alive through {@link #sweepQuietly}, tests and shutdown observe it).
   */
  void sweep() {
    Exception firstFailure = null;
    for (Entry entry : entries.values()) {
      if (entry.state != SessionState.LIVE || !expired(entry)) continue;
      try {
        Exception closeFailure = abandon(entry, false);
        if (firstFailure == null) firstFailure = closeFailure;
      } catch (RuntimeException failure) {
        if (firstFailure == null) firstFailure = failure;
      }
    }
    if (firstFailure != null) throw firstFailure instanceof RuntimeException runtime ? runtime
        : new IllegalStateException("preview session sweep close failure", firstFailure);
  }

  /**
   * H05-CONTINUATION-RESOURCE-CLOSE-01: container shutdown and test teardown. The request/handover protocol per
   * entry: mark {@code shutdownRequested} (no new page execution can begin), then close the entry - if the
   * page-execution CAS is free, shutdown itself performs the one effective abandon; if a next is in flight,
   * shutdown awaits its {@code endRead} latch and then performs the one effective abandon, so the handover happens
   * inside this method's lifecycle and the entry can never stay LIVE with unowned cursor and lease. No manual
   * second sweep, no polling: the busy next releases exactly once and the await observes it.
   */
  @PreDestroy
  public void shutdown() {
    sweeper.shutdownNow();
    List<Entry> handover;
    synchronized (lifecycleLock) {
      if (closed && entries.isEmpty()) return;
      closed = true;
      handover = List.copyOf(entries.values());
    }
    Exception firstFailure = null;
    for (Entry entry : handover) {
      try {
        firstFailure = firstFailure(firstFailure, shutdownOne(entry));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        firstFailure = firstFailure(firstFailure,
            new IllegalStateException("preview session shutdown interrupted", interrupted));
      } catch (RuntimeException failure) {
        firstFailure = firstFailure(firstFailure, failure);
      }
    }
    if (firstFailure != null) throw firstFailure instanceof RuntimeException runtime ? runtime
        : new IllegalStateException("preview session shutdown close failure", firstFailure);
  }

  /** One entry's shutdown handover: flag, then the one effective abandon - now, or after the busy next releases. */
  private Exception shutdownOne(Entry entry) throws InterruptedException {
    CountDownLatch done;
    boolean ownsAbandon;
    synchronized (entry) {
      entry.shutdownRequested = true;
      if (entry.reading.compareAndSet(false, true)) {
        entry.pageDone = new CountDownLatch(1);
        ownsAbandon = true;
        done = null;
      } else {
        ownsAbandon = false;
        done = entry.pageDone;
      }
    }
    if (ownsAbandon) {
      return abandon(entry, true);
    }
    done.await();
    return abandon(entry, false);
  }

  private static Exception firstFailure(Exception first, Exception candidate) {
    return first == null ? candidate : first;
  }
}
