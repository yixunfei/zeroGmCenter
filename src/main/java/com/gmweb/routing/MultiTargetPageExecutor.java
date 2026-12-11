package com.gmweb.routing;

import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.datasource.VerifiedCursorException;
import com.gmweb.routing.MultiTargetContract.TargetRef;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetFieldSets.TargetFieldSets;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.MultiTargetReadBudget;
import com.gmweb.routing.MultiTargetReadResult.TargetReadState;
import com.gmweb.routing.MultiTargetRejection.Code;
import com.gmweb.service.FieldPolicyService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * H05-MULTI-TARGET-READ-CONTINUATION (R1): executes exactly one page of a frozen multi-target preview plan. The
 * collaborators a page touches are the frozen session facts - the plan, the describe evidence and field sets, the
 * frozen decisions, the shared budget (whose deadline, cancellation flag, raw pool and output ceiling accumulate
 * across pages and are never reset by {@code beginPage}), the dependency guard and the EXPLICIT_KEY seen-key state -
 * so a next request re-plans nothing, re-describes nothing and never enlarges a limit.
 *
 * <p>Page semantics: the plan-level output row limit is the per-page limit ({@code beginPage} only archives the
 * page-local counter into {@code totalOutputRows}); the global row order of ORDERED and the serial target order of
 * UNORDERED continue exactly across the page boundary because slots survive the page. A head buffered by the page
 * end stays cached: it was charged raw once when it was fetched, and it is charged output once when a later page
 * really commits it (a probe-kept head already passed the dedup admission at probe time, so its commit skips the
 * key check and never counts itself as a duplicate). Not-entered UNORDERED targets stay NOT_RUN across pages. A
 * page ends either with a proven {@code hasMore=true} (a cached or freshly probed head - a real row of evidence,
 * never a guess) or with every remaining source really drained, the whole close-down and the final dependency
 * review. Any failure or cancellation closes every open resource exactly once, terminalizes the session with the
 * single plan-level terminal record and refuses the current page without retracting the delivered ones.</p>
 */
final class MultiTargetPageExecutor {
  private final DataConnectionService connections;
  private final MultiTargetAudit audit;
  private final MultiTargetPreviewSessions sessions;
  private final FieldPolicyService policies;

  MultiTargetPageExecutor(DataConnectionService connections, MultiTargetAudit audit,
      MultiTargetPreviewSessions sessions, FieldPolicyService policies) {
    this.connections = connections;
    this.audit = audit;
    this.sessions = sessions;
    this.policies = policies;
  }

  /** Freezes the cross-page read state at open time: one slot and one cumulative fact row per target. */
  SessionRead newRead(Plan plan, List<TargetFieldSets> sets, List<TargetEvidence> evidence,
      MultiTargetReadBudget budget, MultiTargetDependencyGuard dependencies) {
    return new SessionRead(plan, sets, evidence, budget, dependencies);
  }

  /** The open page (page 1): describe already happened in the runner, this is the first row window. */
  MultiTargetReadResult openPage(MultiTargetPreviewSessions.Entry entry) {
    return runPage(entry, 1);
  }

  /** A continuation page ({@code page >= 2}) of the same frozen plan under the session CAS. */
  MultiTargetReadResult readPage(MultiTargetPreviewSessions.Entry entry, int page) {
    return runPage(entry, page);
  }

  private MultiTargetReadResult runPage(MultiTargetPreviewSessions.Entry entry, int page) {
    SessionRead read = entry.read;
    MultiTargetReadBudget budget = entry.budget;
    budget.beginPage();
    read.beginPage();
    boolean more;
    try {
      more = read.ordering != null ? orderedPage(entry, read) : unorderedPage(entry, read);
    } catch (MultiTargetRejection rejection) {
      throw failPlan(entry, read, MultiTargetReadRunner.adjudicate(budget, read.plan,
          rejection.failedOrdinal(), rejection.reason(), rejection.getCause()));
    } catch (RuntimeException failure) {
      throw failPlan(entry, read, MultiTargetReadRunner.adjudicate(budget, read.plan,
          MultiTargetRejection.NO_TARGET_ORDINAL, Code.SOURCE_FAILED, failure));
    } catch (Exception failure) {
      throw failPlan(entry, read, MultiTargetReadRunner.adjudicate(budget, read.plan,
          MultiTargetRejection.NO_TARGET_ORDINAL, Code.SOURCE_FAILED, failure));
    }
    if (!more) return finishPlan(entry, read, page);
    return deliverPage(entry, read, page);
  }

  // ------------------------------------------------------------------ ORDERED page: k-way merge over persistent slots

  /** Returns true when the page is full with a proven next page; false when every source is really drained. */
  private boolean orderedPage(MultiTargetPreviewSessions.Entry entry, SessionRead read) throws Exception {
    try {
      while (true) {
        entry.budget.check();
        if (entry.budget.outputFull()) return probeOrdered(entry, read);
        if (!fillWindow(entry, read)) return probeOrdered(entry, read);
        Slot next = minimum(read);
        if (next == null) return false;
        if (!commit(entry, read, next)) return probeOrdered(entry, read);
        next.head = null;
        next.headFromProbe = false;
        read.target(next.ordinal).rows++;
        if (entry.budget.outputFull()) return probeOrdered(entry, read);
        refill(entry, next);
      }
    } catch (Exception failure) {
      closeAllQuietly(read, failure);
      throw failure;
    }
  }

  /**
   * The exhausted page end: close everything exactly once, then the final whole-plan dependency review.
   *
   * <p>H05-CONTINUATION-RESOURCE-CLOSE-01 / H05-CONTINUATION-TERMINAL-DEPENDENCY-01: a failure of the close-down
   * or of the final dependency review enters the same terminal adjudication and audit boundary as an ordinary
   * execution failure - resources are already closed (each exactly once) before the one plan-level terminal is
   * written, the session ends with its stable code, ordinal, cause and priority, the entry is removed and the
   * token can never resolve again. The success terminal's own audit write stays outside that boundary: its store
   * failure propagates raw, exactly like a delivered page's audit, and never produces a second terminal.</p>
   */
  private MultiTargetReadResult finishPlan(MultiTargetPreviewSessions.Entry entry, SessionRead read, int page) {
    try {
      closeAll(read);
      read.hasMore = false;
      entry.dependencies.verifyAll();
    } catch (MultiTargetRejection rejection) {
      throw failPlan(entry, read, MultiTargetReadRunner.adjudicate(entry.budget, read.plan,
          rejection.failedOrdinal(), rejection.reason(), rejection));
    } catch (RuntimeException failure) {
      throw failPlan(entry, read, MultiTargetReadRunner.adjudicate(entry.budget, read.plan,
          MultiTargetRejection.NO_TARGET_ORDINAL, Code.SOURCE_FAILED, failure));
    }
    sessions.finish(entry, MultiTargetPreviewSessions.SessionState.FINISHED);
    if (entry.uniquenessCalls == 0)
      audit.terminal(MultiTargetAudit.ACTION_PREVIEW_FINISHED, entry.planId, entry.datasetId, entry.targetCount,
          MultiTargetRejection.NO_TARGET_ORDINAL, MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW,
          entry.fieldsCalls, read.leaseAttempts, read.dispatches, read.rowQueries, entry.budget.rawRows());
    else
      audit.terminal(MultiTargetAudit.ACTION_PREVIEW_FINISHED, entry.planId, entry.datasetId, entry.targetCount,
          MultiTargetRejection.NO_TARGET_ORDINAL, MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW,
          entry.fieldsCalls, entry.uniquenessCalls, read.leaseAttempts, read.dispatches, read.rowQueries,
          entry.budget.rawRows());
    return buildResult(entry, read, page, false, null);
  }

  /** The page was consumed; then one page-level record. A failing audit store propagates raw: page stays live. */
  private MultiTargetReadResult deliverPage(MultiTargetPreviewSessions.Entry entry, SessionRead read, int page) {
    read.hasMore = true;
    sessions.consumePage(entry, page);
    audit.page(entry.planId, entry.datasetId, page, read.pageRows().size());
    return buildResult(entry, read, page, true,
        new MultiTargetReadResult.Continuation(entry.token, page, page + 1));
  }

  /** Failure: every open resource closed exactly once, one terminal, session gone, current page never delivered. */
  private MultiTargetRejection failPlan(MultiTargetPreviewSessions.Entry entry, SessionRead read,
      MultiTargetRejection terminal) {
    Code reason = terminal.reason();
    sessions.finish(entry, reason == Code.CANCELLED ? MultiTargetPreviewSessions.SessionState.CANCELLED
        : MultiTargetPreviewSessions.SessionState.FAILED);
    String action = reason == Code.CANCELLED ? MultiTargetAudit.ACTION_CANCELLED
        : reason == Code.CONTRACT_MISMATCH ? MultiTargetAudit.ACTION_REJECTED : MultiTargetAudit.ACTION_FAILED;
    audit.terminal(action, entry.planId, entry.datasetId, entry.targetCount, terminal.failedOrdinal(), reason.code(),
        entry.fieldsCalls, entry.uniquenessCalls, read.leaseAttempts, read.dispatches, read.rowQueries,
        entry.budget.rawRows());
    return terminal;
  }

  private MultiTargetReadResult buildResult(MultiTargetPreviewSessions.Entry entry, SessionRead read, int page,
      boolean hasMore, MultiTargetReadResult.Continuation continuation) {
    return new MultiTargetReadResult(entry.planId, entry.request.mode(), entry.request.dedup(),
        hasMore ? MultiTargetReadResult.PLAN_STATE_PREVIEW_PAGE : MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED,
        entry.fieldsCalls, entry.uniquenessCalls, read.leaseAttempts, read.dispatches, read.rowQueries,
        entry.budget.rawRows(), entry.budget.usedRawBytes(), read.pageRows().size(), entry.budget.outputBytes(),
        entry.logicalOutput, read.pageRows(), hasMore, MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW, false,
        true, read.summaries(), entry.plan.query().dedupKeys(), entry.dedup == null ? 0L : entry.dedup.seenKeys(),
        entry.dedup == null ? 0L : entry.dedup.seenKeyBytes(),
        entry.dedup == null ? 0L : entry.dedup.dropped(),
        entry.dedup == null ? 0L : entry.dedup.probeDropped(), continuation, entry.budget.totalOutputRows());
  }

  // ------------------------------------------------------------------ shared slot mechanics (ORDERED + UNORDERED)

  /** Verifies the binding, leases once, opens the verified cursor once and fills the first head. */
  private void open(SessionRead read, Slot slot) throws Exception {
    TargetPlan target = read.plan.targets().get(slot.ordinal);
    TargetEvidence evidence = read.evidence.get(slot.ordinal);
    read.dependencies.verify(target);
    read.budget.check();
    read.leaseAttempts++;
    try {
      slot.lease = connections.lease(target.dependency().connectionId());
      read.budget.check();
      ReadRequest physical = MultiTargetReadRunner.physicalRequest(read.plan, target, evidence);
      List<com.gmweb.datasource.DataContract.Field> compile = MultiTargetReadSupport.fields(evidence, false);
      List<com.gmweb.datasource.DataContract.Field> expected = MultiTargetReadSupport.fields(evidence, true);
      slot.cursor = slot.lease.session().openVerifiedCursor(physical, compile, expected, read.budget::check);
      if (slot.cursor == null) throw new IllegalStateException("verified cursor session returned no cursor");
      recordDispatch(read, slot.ordinal);
      read.target(slot.ordinal).read();
      fill(read, slot);
    } catch (Exception failure) {
      if (MultiTargetReadSupport.wasDispatched(failure)) recordDispatch(read, slot.ordinal);
      release(slot, failure);
      if (failure instanceof MultiTargetRejection rejection) throw rejection;
      Code code = failure instanceof VerifiedCursorException fact
          && fact.reason() == VerifiedCursorException.Reason.SCHEMA_DRIFT ? Code.SCHEMA_DRIFT : Code.SOURCE_FAILED;
      throw MultiTargetReadSupport.rejection(code, read.plan, slot.ordinal, failure);
    }
  }

  private static void recordDispatch(SessionRead read, int ordinal) {
    TargetRead target = read.target(ordinal);
    if (target.rowQueries == 0) {
      target.rowQueries = 1;
      read.dispatches++;
      read.rowQueries++;
    }
  }

  /**
   * One fetch: the per-row binding review, the raw charge and the head placement; a null drains the slot.
   * H05-CONTINUATION-RESOURCE-CLOSE-01: a close failure of that drain surfaces as itself - it is never ignored,
   * the page's failure boundary turns it into the plan's one SOURCE_FAILED terminal.
   */
  private void fill(SessionRead read, Slot slot) throws Exception {
    Map<String, Object> raw = fetch(read, slot);
    if (raw == null) {
      Exception closeFailure = release(slot, null);
      if (closeFailure != null) throw closeFailure;
      slot.exhausted = true;
      return;
    }
    slot.head = raw;
  }

  private Map<String, Object> fetch(SessionRead read, Slot slot) throws Exception {
    if (!read.budget.canScanAnotherRow()) {
      throw MultiTargetReadSupport.rejection(Code.BUDGET, read.plan, slot.ordinal, null);
    }
    Map<String, Object> raw = slot.cursor.next();
    if (raw == null) return null;
    read.budget.chargeRawRow();
    int rawBytes = MultiTargetReadSupport.bytes(raw, read.plan, slot.ordinal);
    if (read.budget.exceedsRawBytes(rawBytes)) {
      throw MultiTargetReadSupport.rejection(Code.BUDGET, read.plan, slot.ordinal, null);
    }
    read.budget.chargeRawBytes(rawBytes);
    read.dependencies.verify(read.plan.targets().get(slot.ordinal));
    read.budget.check();
    return raw;
  }

  /**
   * Closes cursor and lease exactly once in the fixed cursor-then-lease order; a close failure surfaces to the
   * caller or onto the primary failure, never swallowed. H05-CONTINUATION-RESOURCE-CLOSE-01: with no external
   * primary, the cursor failure stays the first fact and a lease failure of the same slot rides it suppressed -
   * the second close failure is never lost just because the first one already exists. Idempotent: a slot whose
   * cursor or lease is already gone is skipped, so a second pass closes nothing again.
   */
  private static Exception release(Slot slot, Exception primary) {
    Exception first = null;
    try {
      if (slot.cursor != null) slot.cursor.close();
    } catch (Exception failure) {
      if (primary != null) primary.addSuppressed(failure);
      else first = failure;
    } finally {
      slot.cursor = null;
      try {
        if (slot.lease != null) slot.lease.close();
      } catch (Exception failure) {
        if (primary != null) primary.addSuppressed(failure);
        else if (first == null) first = failure;
        else first.addSuppressed(failure);
      } finally {
        slot.lease = null;
      }
    }
    slot.head = null;
    slot.headFromProbe = false;
    return first;
  }

  /**
   * H05-CONTINUATION-RESOURCE-CLOSE-01: the one close responsibility for every slot of a cross-page read, shared
   * by the executor's own page ends and by the session repository's abandon/shutdown paths. Every slot closes once
   * (cursor then lease); the first failure becomes the primary fact and later close failures ride it suppressed.
   * Returns the first failure, or null when every close succeeded - the caller decides how it surfaces.
   */
  static Exception closeAllSlots(SessionRead read) {
    Exception primary = null;
    for (Slot slot : read.slots) {
      Exception failure = release(slot, primary);
      if (primary == null) primary = failure;
    }
    return primary;
  }

  /** The success-path close-down: every slot exactly once; a close failure is the plan's SOURCE_FAILED. */
  private void closeAll(SessionRead read) {
    Exception primary = closeAllSlots(read);
    if (primary != null) {
      throw MultiTargetReadSupport.rejection(Code.SOURCE_FAILED, read.plan, MultiTargetRejection.NO_TARGET_ORDINAL,
          primary);
    }
  }

  private void closeAllQuietly(SessionRead read, Exception primary) {
    for (Slot slot : read.slots) release(slot, primary);
  }

  // ------------------------------------------------------------------ ORDERED merge helpers

  /** Fills first heads for every route that has none yet; stops when the page window is already full. */
  private boolean fillWindow(MultiTargetPreviewSessions.Entry entry, SessionRead read) throws Exception {
    if (entry.budget.outputFull()) return false;
    for (Slot slot : read.slots) {
      if (slot.exhausted || slot.head != null) continue;
      if (slot.cursor == null && slot.probed) continue;
      if (slot.cursor == null) open(read, slot);
      else fill(read, slot);
      if (entry.budget.outputFull()) break;
    }
    return true;
  }

  private Slot minimum(SessionRead read) {
    Slot minimum = null;
    for (Slot slot : read.slots) {
      if (slot.head == null) continue;
      if (minimum == null || read.ordering.compare(new MultiTargetOrdering.Row(slot.ordinal, slot.head),
          new MultiTargetOrdering.Row(minimum.ordinal, minimum.head)) < 0) minimum = slot;
    }
    return minimum;
  }

  private void refill(MultiTargetPreviewSessions.Entry entry, Slot slot) throws Exception {
    if (slot.probed) return;
    fill(entry.read, slot);
  }

  /**
   * The commit pipeline of one head: the window gate, the EXPLICIT_KEY admission (skipped for a probe-kept head,
   * which already passed it at probe time), the mapping, the per-row binding review, the output byte ceiling and
   * the real output charge. Returns false with the head retained when the page window is already full.
   */
  private boolean commit(MultiTargetPreviewSessions.Entry entry, SessionRead read, Slot slot) throws Exception {
    if (entry.budget.outputFull()) return false;
    if (entry.dedup != null && !slot.headFromProbe && !entry.dedup.firstSeen(slot.ordinal, slot.head, false)) {
      return true;
    }
    Map<String, Object> logical = MultiTargetReadRunner.translate(read.plan, read.plan.targets().get(slot.ordinal),
        slot.head, entry.decisions, read.evidence.get(slot.ordinal), policies);
    read.dependencies.verify(read.plan.targets().get(slot.ordinal));
    int outputBytes = MultiTargetReadSupport.bytes(logical, read.plan, slot.ordinal);
    if (entry.budget.exceedsOutput(outputBytes)) {
      throw MultiTargetReadSupport.rejection(Code.BUDGET, read.plan, slot.ordinal, null);
    }
    entry.budget.chargeOutputRow(outputBytes);
    read.pageRows().add(logical);
    return true;
  }

  /**
   * The page-end probe with head keeping: a buffered head anywhere already proves a next page (it stays cached for
   * it); otherwise one real probe row per still-open route is fetched and kept. With EXPLICIT_KEY the probe walks
   * keys first and only a first-seen key proves the next page - without inflating the output window.
   *
   * <p>H05-CONTINUATION-BUDGET-END-01: a spent raw scan budget with no buffered head anywhere is a plan-level
   * budget end while any source's EOF is still unproven - the existing BUDGET failure applies, never a silent
   * {@code hasMore=false} that {@code finishPlan} would report as PREVIEW_FINISHED. The check sits inside the
   * walk, so only a slot whose EOF was never proven raises it; every remaining source really drained still ends
   * with the legitimate false.</p>
   */
  private boolean probeOrdered(MultiTargetPreviewSessions.Entry entry, SessionRead read) throws Exception {
    if (entry.dedup == null) {
      for (Slot slot : read.slots) if (slot.head != null) return true;
      for (Slot slot : read.slots) {
        if (slot.exhausted || slot.probed) continue;
        if (!entry.budget.canScanAnotherRow()) {
          throw MultiTargetReadSupport.rejection(Code.BUDGET, read.plan, slot.ordinal, null);
        }
        slot.probed = true;
        if (slot.cursor == null) {
          open(read, slot);
        } else {
          Map<String, Object> raw = fetch(read, slot);
          if (raw == null) {
            slot.exhausted = true;
            continue;
          }
          slot.head = raw;
        }
        if (slot.head != null) return true;
      }
      return false;
    }
    return probeUnique(entry, read);
  }

  /** The EXPLICIT_KEY probe: keys are checked in probe mode; a unique kept head is the next page's first row. */
  private boolean probeUnique(MultiTargetPreviewSessions.Entry entry, SessionRead read) throws Exception {
    for (Slot slot : read.slots) {
      if (slot.exhausted || slot.probed) continue;
      slot.probed = true;
      if (slot.cursor == null && !slot.hasHead()) open(read, slot);
      while (true) {
        if (!slot.hasHead()) {
          if (slot.cursor == null) break;
          if (!entry.budget.canScanAnotherRow()) {
            throw MultiTargetReadSupport.rejection(Code.BUDGET, read.plan, slot.ordinal, null);
          }
          Map<String, Object> raw = fetch(read, slot);
          if (raw == null) {
            Exception closeFailure = release(slot, null);
            if (closeFailure != null) throw closeFailure;
            break;
          }
          slot.head = raw;
        }
        Map<String, Object> head = slot.head;
        slot.head = null;
        if (entry.dedup.firstSeen(slot.ordinal, head, true)) {
          slot.head = head;
          slot.headFromProbe = true;
          return true;
        }
      }
    }
    return false;
  }

  // ------------------------------------------------------------------ UNORDERED page: serial targets over persistent slots

  /** Returns true when the page is full with a proven next page; false when every target is really drained. */
  private boolean unorderedPage(MultiTargetPreviewSessions.Entry entry, SessionRead read) throws Exception {
    try {
      while (true) {
        if (entry.budget.outputFull()) return probeUnordered(entry, read);
        entry.budget.check();
        Slot slot = current(read);
        if (slot == null) return false;
        if (slot.head == null) {
          if (slot.cursor == null) open(read, slot);
          else fill(read, slot);
          if (slot.head == null) continue;
        }
        if (!commit(entry, read, slot)) return probeUnordered(entry, read);
        slot.head = null;
        read.target(slot.ordinal).rows++;
        if (entry.budget.outputFull()) return probeUnordered(entry, read);
        fill(read, slot);
      }
    } catch (Exception failure) {
      closeAllQuietly(read, failure);
      throw failure;
    }
  }

  /** The first not-yet-drained slot in serial ordinal order; slots before it stay closed forever. */
  private Slot current(SessionRead read) {
    for (Slot slot : read.slots) {
      if (!slot.exhausted) return slot;
    }
    return null;
  }

  /**
   * The UNORDERED page-end probe: a buffered or freshly fetched row of the current serial position is the real
   * evidence and stays the cached head; drained targets are released once and the walk continues to the next
   * serial target, so a not-entered target keeps NOT_RUN until a later page really opens it.
   *
   * <p>H05-CONTINUATION-BUDGET-END-01: reaching a not-drained slot with the raw scan budget already spent is a
   * plan-level budget end - the EOF of that source was never proven, so the existing BUDGET failure applies, never
   * a silent {@code hasMore=false}. Only slots that really proved their EOF (or the already-drained set) fall
   * through to the legitimate false.</p>
   */
  private boolean probeUnordered(MultiTargetPreviewSessions.Entry entry, SessionRead read) throws Exception {
    for (Slot slot : read.slots) {
      if (slot.exhausted) continue;
      if (slot.head != null) return true;
      if (slot.probed) continue;
      slot.probed = true;
      if (!entry.budget.canScanAnotherRow()) {
        throw MultiTargetReadSupport.rejection(Code.BUDGET, read.plan, slot.ordinal, null);
      }
      if (slot.cursor == null) {
        open(read, slot);
        if (slot.head != null) return true;
        continue;
      }
      Map<String, Object> raw = fetch(read, slot);
      if (raw == null) {
        Exception closeFailure = release(slot, null);
        if (closeFailure != null) throw closeFailure;
        slot.exhausted = true;
        continue;
      }
      slot.head = raw;
      return true;
    }
    return false;
  }

  // ------------------------------------------------------------------ cross-page state

  /** One route's persistent row channel: the lease and cursor survive page boundaries while a head is cached. */
  static final class Slot {
    final int ordinal;
    ConnectorSessions.Lease lease;
    QueryCursor cursor;
    Map<String, Object> head;
    boolean headFromProbe;
    boolean exhausted;
    boolean probed;

    Slot(int ordinal) { this.ordinal = ordinal; }

    boolean hasHead() { return head != null; }
  }

  /** One target's cumulative row-phase facts across every delivered page of the plan. */
  static final class TargetRead {
    final int ordinal;
    final int fieldsCalls;
    int rowQueries;
    int rows;
    TargetReadState state = TargetReadState.NOT_RUN;

    TargetRead(int ordinal, int fieldsCalls) {
      this.ordinal = ordinal;
      this.fieldsCalls = fieldsCalls;
    }

    void read() { state = TargetReadState.READ; }
  }

  /** The frozen cross-page row-phase state: persistent slots, cumulative counters and the current page rows. */
  static final class SessionRead {
    final Plan plan;
    final List<TargetEvidence> evidence;
    final MultiTargetOrdering ordering;
    final List<Slot> slots;
    final List<TargetRead> targets;
    final MultiTargetReadBudget budget;
    final MultiTargetDependencyGuard dependencies;
    int leaseAttempts;
    int dispatches;
    int rowQueries;
    private List<Map<String, Object>> pageRows = new ArrayList<>();
    private boolean hasMore;

    SessionRead(Plan plan, List<TargetFieldSets> sets, List<TargetEvidence> evidence,
        MultiTargetReadBudget budget, MultiTargetDependencyGuard dependencies) {
      this.plan = plan;
      this.evidence = List.copyOf(evidence);
      this.ordering = plan.mode() == MultiTargetContract.ReadMode.ORDERED
          ? MultiTargetOrdering.of(plan, sets, evidence) : null;
      this.slots = new ArrayList<>();
      this.targets = new ArrayList<>();
      for (int ordinal = 0; ordinal < plan.targets().size(); ordinal++) {
        slots.add(new Slot(ordinal));
        targets.add(new TargetRead(ordinal, evidence.get(ordinal).fieldsCalls()));
      }
      this.budget = budget;
      this.dependencies = dependencies;
    }

    void beginPage() {
      pageRows = new ArrayList<>();
      hasMore = false;
      for (Slot slot : slots) slot.probed = false;
    }

    List<Map<String, Object>> pageRows() { return pageRows; }

    TargetRead target(int ordinal) { return targets.get(ordinal); }

    List<MultiTargetReadResult.TargetReadSummary> summaries() {
      List<MultiTargetReadResult.TargetReadSummary> summaries = new ArrayList<>();
      for (TargetRead target : targets) {
        boolean hasMore = slots.get(target.ordinal).head != null;
        summaries.add(new MultiTargetReadResult.TargetReadSummary(target.ordinal, target.state, target.fieldsCalls,
            target.rowQueries, target.rows, hasMore));
      }
      return List.copyOf(summaries);
    }
  }
}
