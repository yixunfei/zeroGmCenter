package com.gmweb.routing;

import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetFieldSets.TargetFieldSets;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.MultiTargetRejection.Code;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Bounded k-way merge of one ORDERED preview batch (H05-MULTI-TARGET-READ-ORDERED R1, design 閹?.2).
 *
 * <p>The window is exactly the plan's target list, so it is at most {@code MAX_TARGETS = 8}: one lease and at most
 * one cursor per target, and one buffered head row per route. A route is filled only while the caller's output window
 * still has room, so no target ever holds more than its current head and nothing is read into memory to be re-sorted.
 * Every route produces rows monotonic in {@code T} (SQL {@code ORDER BY sort, stableKey}) and the single
 * {@link MultiTargetOrdering} comparator picks the global minimum of the current heads; a tie is settled by route id,
 * binding id and finally the request ordinal, exactly like the tuple itself. A route whose cursor is drained is
 * released immediately and stays out of the merge - it is never the cause of a batch that drops other routes' rows.</p>
 *
 * <p>All external work stays inside the accepted invariants: each fetch charges the plan-level raw row and raw byte
 * budgets and re-reviews the source after the remote read returned; each open and each commit runs the shared
 * cancellation/deadline guard; every route is released once and the whole window is closed exactly once before this
 * method returns or throws. A failure of any required target fails the whole batch - this class never swallows it,
 * never writes an audit record and never labels the batch complete. The success terminal and its exception boundary
 * stay with the runner (design 閹?/STATE-01, D04).</p>
 */
final class MultiTargetOrderedMerge {
  /** The delivery pipeline of one raw row: map, mask, append {@code __gm_target} and commit, or drop it as a probe. */
  interface Pipeline {
    /** Commits one mapped row; false means the caller's plan-level output window is already full. */
    boolean commit(TargetPlan target, Map<String, Object> raw);
  }

  /** Per-target facts this merge really produced, reported back for the batch summary. */
  interface SlotFacts {
    void leased(int ordinal);

    void dispatched(int ordinal, QueryCursor cursor);
  }

  private final Plan plan;
  private final List<TargetFieldSets> sets;
  private final List<TargetEvidence> evidence;
  private final MultiTargetOrdering ordering;
  private final DataConnectionService connections;
  private final MultiTargetReadBudget budget;
  private final MultiTargetDependencyGuard dependencies;
  private final MultiTargetDedupKeys.State dedup;

  MultiTargetOrderedMerge(Plan plan, List<TargetFieldSets> sets, List<TargetEvidence> evidence,
      DataConnectionService connections, MultiTargetReadBudget budget, MultiTargetDependencyGuard dependencies,
      MultiTargetDedupKeys.State dedup) {
    this.plan = plan;
    this.sets = sets;
    this.evidence = evidence;
    this.ordering = MultiTargetOrdering.of(plan, sets, evidence);
    this.connections = connections;
    this.budget = budget;
    this.dependencies = dependencies;
    this.dedup = dedup;
  }

  /**
   * Runs the merge to the end of this preview batch and answers whether more rows really remain: a buffered head or a
   * probe row that was fetched and discarded proves it, a refused commit or a drained window does not. Exceptions -
   * budget, deadline, cancellation, dependency drift, source or schema failure - leave with every taken cursor and
   * lease already closed.
   */
  boolean run(Pipeline pipeline, SlotFacts facts) throws Exception {
    List<Slot> slots = new ArrayList<>();
    for (int ordinal = 0; ordinal < plan.targetCount(); ordinal++) slots.add(new Slot(ordinal));
    Exception primary = null;
    try {
      while (true) {
        budget.check();
        // A route that was finally drained is only re-read by the single probe below; every other route answers
        // before the merge may pick a minimum, because a drained route can never be the minimum again.
        if (!fillWindow(slots, pipeline, facts)) return probe(slots, pipeline, facts);
        Slot next = minimum(slots);
        if (next == null) return false;
        if (!pipeline.commit(plan.targets().get(next.ordinal), next.head)) return probe(slots, pipeline, facts);
        next.head = null;
        // The caller's plan-level output window is shared by the whole merge: once the commit filled it, any still
        // buffered head already proves hasMore, so no route is refilled for a full window. Only a commit with room
        // left refills the route it just consumed - exactly one buffered head per route is ever held.
        if (budget.outputFull()) return probe(slots, pipeline, facts);
        refill(next);
      }
    } catch (Exception failure) {
      primary = failure;
      throw failure;
    } finally {
      // The primary failure keeps its own stable code, ordinal and identity: a closing failure of the batch
      // teardown is only ever suppressed onto it, never raised in its place.
      if (primary == null) closeAll(slots);
      else closeAllQuietly(slots, primary);
    }
  }

  /**
   * Fills the window for this round: every route that is not finally drained really has to answer. Returns false
   * exactly when the caller's plan-level output window is already full, which ends this batch with the one probe.
   */
  private boolean fillWindow(List<Slot> slots, Pipeline pipeline, SlotFacts facts) throws Exception {
    if (budget.outputFull()) return false;
    for (Slot slot : slots) {
      if (slot.usable()) open(slot, pipeline, facts);
      // The plan-level output window is the shared budget: once it is full, a later route is not opened at all in
      // this batch, so an unreachable route can never cost a lease or a row query.
      if (budget.outputFull()) break;
    }
    return true;
  }

  /** A route needs its first open exactly when it never had one and was not finally drained. */
  private static boolean needsFirstOpen(Slot slot) {
    return slot.cursor == null && !slot.exhausted && !slot.probed;
  }
  /** The tuple-minimal head of the filled window, or {@code null} when every route is finally drained. */
  private Slot minimum(List<Slot> slots) {
    Slot best = null;
    for (Slot slot : slots)
      if (slot.hasHead() && (best == null || ordering.compare(row(slot), row(best)) < 0)) best = slot;
    return best;
  }

  /**
   * Takes one route's lease and opens its single verified cursor, then buffers its head row when it has one. The
   * frozen dependency is re-verified before anything external is taken (design r6 §1.5/M13): a revocation or a
   * binding drift known after the describe exits here with its own stable code and ordinal, before any lease, row
   * query or row of this route exists.
   */
  private void open(Slot slot, Pipeline pipeline, SlotFacts facts) throws Exception {
    dependencies.verify(plan.targets().get(slot.ordinal));
    budget.check();
    facts.leased(slot.ordinal());
    try {
      slot.lease = connections.lease(connectionId(slot.ordinal()));
      budget.check();
      slot.cursor = openCursor(slot, facts);
      if (slot.cursor == null) throw new IllegalStateException("verified cursor session returned no cursor");
      fill(slot);
    } catch (RuntimeException failure) {
      // Whatever was really taken for this route (a lease, a cursor, a dispatched row query) stays counted and is
      // closed exactly once here; the primary failure keeps its own identity and type.
      releaseQuietly(slot, failure);
      throw failure;
    } catch (Exception failure) {
      releaseQuietly(slot, failure);
      throw failure;
    }
  }

  /** Closes what this route took after a failure without masking the primary failure; the caller rethrows it. */
  private void releaseQuietly(Slot slot, Exception primary) {
    try {
      release(slot);
    } catch (Exception closeFailure) {
      if (closeFailure != primary) primary.addSuppressed(closeFailure);
    }
  }

  /** Opens the route's one verified row query from the frozen compile/result evidence and the pushed-down order. */
  private QueryCursor openCursor(Slot slot, SlotFacts facts) throws Exception {
    TargetPlan target = plan.targets().get(slot.ordinal());
    TargetEvidence frozen = evidence.get(slot.ordinal());
    TargetFieldSets set = sets.get(slot.ordinal());
    QueryCursor cursor = slot.lease.session().openVerifiedCursor(physicalRequest(target, frozen, set),
        MultiTargetReadSupport.fields(frozen, false), MultiTargetReadSupport.fields(frozen, true), budget::check);
    // A session that returned no cursor broke the verified-cursor contract; no dispatch fact can be proven for it.
    if (cursor != null) facts.dispatched(slot.ordinal(), cursor);
    return cursor;
  }

  /** One real row from a route; a drained cursor releases the route instead of keeping its resources. */
  private void fill(Slot slot) throws Exception {
    Map<String, Object> raw = fetch(slot);
    if (raw == null) {
      release(slot);
      return;
    }
    slot.head = raw;
  }

  /**
   * Refills the route whose head was just committed. A route that has already been probed in this batch is left
   * alone: the probe already looked for its next row once, and reading it a second time would be a second probe of
   * the same route instead of the one bounded probe per batch.
   */
  private void refill(Slot slot) throws Exception {
    if (slot.probed) return;
    fill(slot);
  }

  /**
   * Fetches the next row of one route: the plan-level scan allowance, the row itself, its immediate scan fact, its
   * raw bytes, the shared guard and the post-read source review. A row that does not pass any of these never becomes
   * a head, and the already-fetched row stays counted as scanned.
   */
  private Map<String, Object> fetch(Slot slot) throws Exception {
    if (!budget.canScanAnotherRow()) throw rejection(Code.BUDGET, slot.ordinal(), null);
    Map<String, Object> raw = slot.cursor.next();
    if (raw == null) return null;
    budget.chargeRawRow();
    int rawBytes = MultiTargetReadSupport.bytes(raw, plan, slot.ordinal());
    if (budget.exceedsRawBytes(rawBytes)) throw rejection(Code.BUDGET, slot.ordinal(), null);
    budget.chargeRawBytes(rawBytes);
    dependencies.verify(plan.targets().get(slot.ordinal()));
    budget.check();
    return raw;
  }

  /** Frees one route's resources exactly once: its cursor first, then its lease; a close failure fails the batch. */
  private void release(Slot slot) throws Exception {
    Exception closeFailure = close(slot.cursor);
    slot.cursor = null;
    if (slot.lease != null) {
      try {
        slot.lease.close();
      } catch (RuntimeException failure) {
        if (closeFailure == null) closeFailure = failure;
      }
      slot.lease = null;
    }
    slot.exhausted = true;
    if (closeFailure != null) throw rejection(Code.SOURCE_FAILED, slot.ordinal(), closeFailure);
  }

  /**
   * The end of the merge window: exactly one more real row is looked for, and it is discarded with its route, so
   * {@code hasMore} is never an inference. A route that still holds its buffered head already proves more rows; a
   * route that was already finally drained is never read again; a route with an open cursor is read once more
   * without a second open. No probe is started when the scan budget cannot admit one more row. Under EXPLICIT_KEY
   * the probe is key-aware instead: only a row with a first-seen dedup key proves more rows (see
   * {@link #probeUnique}).
   */
  private boolean probe(List<Slot> slots, Pipeline pipeline, SlotFacts facts) throws Exception {
    if (dedup != null) return probeUnique(slots, pipeline, facts);
    // A still buffered head already proves more rows and costs no scan budget; only a window without any cached
    // head may spend the one real probe row, and only while the scan allowance admits it.
    for (Slot slot : slots) if (slot.hasHead()) return true;
    if (!budget.canScanAnotherRow()) return false;
    for (Slot slot : slots) {
      if (slot.probed || slot.exhausted) continue;
      slot.probed = true;
      if (slot.cursor != null) {
        if (probeFill(slot)) return true;
      } else {
        open(slot, pipeline, facts);
        if (slot.hasHead()) {
          slot.head = null;
          return true;
        }
      }
    }
    return false;
  }

  /**
   * The dedup-aware end of the merge window (design §3.3): only a row whose encoded key was never seen in this
   * execution may prove {@code hasMore}. A buffered head or a freshly fetched probe row with a repeated key is
   * dropped with its raw-side billing already charged, and the same route keeps looking - inside its single probe
   * lifecycle, without a second open and without ever re-reading a taken head - until a unique key, a drained
   * source, cancellation, the deadline or a dependency verdict ends the search. A route that would need one more
   * scan while the scan allowance is exhausted ends the batch with the stable BUDGET rejection instead of claiming
   * {@code hasMore=false} (H05-DEDUP-PROBE-BUDGET-01); the unordered probe keeps its accepted conservative boundary.
   */
  private boolean probeUnique(List<Slot> slots, Pipeline pipeline, SlotFacts facts) throws Exception {
    for (Slot slot : slots) {
      if (slot.probed || slot.exhausted) continue;
      slot.probed = true;
      if (slot.cursor == null && !slot.hasHead()) open(slot, pipeline, facts);
      while (true) {
        if (!slot.hasHead()) {
          // H05-DEDUP-PROBE-BUDGET-01: a buffered head is answered first and costs no scan allowance. A route that
          // still needs one more scan to decide - neither a unique key proven nor its end really reached - may never
          // turn an exhausted scan allowance into "no more rows": that unknown is the stable BUDGET rejection of
          // this route, with its real ordinal and the scan facts kept (design §3.3, exact-fit budget ladder).
          if (slot.cursor == null) break;
          if (!budget.canScanAnotherRow()) throw rejection(Code.BUDGET, slot.ordinal(), null);
          Map<String, Object> raw = fetch(slot);
          if (raw == null) {
            release(slot);
            break;
          }
          slot.head = raw;
        }
        // The evaluated row is never re-read and never becomes a commit: a unique key proves more rows, a repeated
        // key keeps only its raw billing, and neither side charges the output window for a probe candidate.
        Map<String, Object> head = slot.head;
        slot.head = null;
        if (dedup.firstSeen(slot.ordinal, head, true)) return true;
      }
    }
    return false;
  }

  /** One probe row of an already open route, discarded immediately; false means the route is finally drained. */
  private boolean probeFill(Slot slot) throws Exception {
    Map<String, Object> raw = fetch(slot);
    if (raw == null) {
      release(slot);
      return false;
    }
    slot.head = null;
    return true;
  }

  /** The single closing point of the window: every taken cursor, then every taken lease, each exactly once. */
  private void closeAll(List<Slot> slots) throws Exception {
    Exception closeFailure = null;
    for (Slot slot : slots) {
      Exception failure = close(slot.cursor);
      slot.cursor = null;
      if (closeFailure == null) closeFailure = failure;
    }
    for (Slot slot : slots) {
      if (slot.lease == null) continue;
      try {
        slot.lease.close();
      } catch (RuntimeException failure) {
        if (closeFailure == null) closeFailure = failure;
      }
      slot.lease = null;
    }
    if (closeFailure != null)
      throw rejection(Code.SOURCE_FAILED, MultiTargetRejection.NO_TARGET_ORDINAL, closeFailure);
  }

  /**
   * The same closing of the whole window after a primary failure: every taken cursor and lease is still closed
   * exactly once, but a closing failure is suppressed onto the primary failure instead of replacing its stable
   * code, ordinal or priority.
   */
  private void closeAllQuietly(List<Slot> slots, Exception primary) {
    try {
      closeAll(slots);
    } catch (Exception closeFailure) {
      if (closeFailure != primary) primary.addSuppressed(closeFailure);
    }
  }

  private static Exception close(QueryCursor cursor) {
    if (cursor == null) return null;
    try {
      cursor.close();
      return null;
    } catch (Exception failure) {
      return failure;
    }
  }

  /**
   * The physical row query of one route: the frozen result columns as the SELECT projection (projection first, then
   * the unprojected sort/stable-key columns that must really be returned to be compared), the enforced conditions
   * first and then the user's, and the pushed-down order {@code sort, stableKey}. The route constants
   * {@code routeId/bindingId/ordinal} are per-target values, so the same ascending, null-last tuple order holds
   * inside the route and in the merge comparator.
   */
  private ReadRequest physicalRequest(TargetPlan target, TargetEvidence frozen, TargetFieldSets set) {
    List<Filter> filters = new ArrayList<>(target.enforcedFilters());
    for (Filter user : plan.query().filters()) {
      String physical = MultiTargetReadSupport.physicalOf(target, user.field());
      if (physical == null) throw MultiTargetReadSupport.mismatch(plan, target.ordinal());
      filters.add(new Filter(physical, user.operator(), user.value()));
    }
    List<Sort> sort = new ArrayList<>();
    for (Sort requested : plan.query().sort()) {
      String physical = MultiTargetReadSupport.physicalOf(target, requested.field());
      if (physical == null) throw MultiTargetReadSupport.mismatch(plan, target.ordinal());
      sort.add(new Sort(physical, requested.descending()));
    }
    for (String physical : set.stableKeyPhysical()) if (!contains(sort, physical)) sort.add(new Sort(physical, false));
    return new ReadRequest(target.namespace(), target.object(), frozen.expectedResultFields(), filters, sort,
        plan.query().limit(), null, null, null, null);
  }

  private static boolean contains(List<Sort> sort, String physical) {
    for (Sort item : sort) if (item.field().equals(physical)) return true;
    return false;
  }

  private long connectionId(int ordinal) {
    return plan.targets().get(ordinal).dependency().connectionId();
  }

  private MultiTargetOrdering.Row row(Slot slot) {
    return new MultiTargetOrdering.Row(slot.ordinal, slot.head);
  }

  private MultiTargetRejection rejection(Code code, int ordinal, Throwable cause) {
    return MultiTargetReadSupport.rejection(code, plan, ordinal, cause);
  }

  /** One route of the window: its lease, its cursor, its single buffered head and its drained flag. */
  private static final class Slot {
    private final int ordinal;
    private ConnectorSessions.Lease lease;
    private QueryCursor cursor;
    private Map<String, Object> head;
    private boolean exhausted;
    private boolean probed;

    Slot(int ordinal) { this.ordinal = ordinal; }

    /** The route still has to be filled: it holds no head yet and its cursor was not finally drained. */
    boolean usable() { return head == null && needsFirstOpen(this); }

    boolean hasHead() { return head != null; }

    int ordinal() { return ordinal; }
  }
}
