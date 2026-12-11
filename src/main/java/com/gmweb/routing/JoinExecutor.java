package com.gmweb.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.datasource.VerifiedCursorException;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinExecuteFailure.Code;
import com.gmweb.routing.JoinExecuteFailure.Facts;
import com.gmweb.routing.JoinExecuteFailure.SideFacts;
import com.gmweb.routing.JoinKeyCodec.KeySpec;
import com.gmweb.routing.JoinPlan.OutputColumn;
import com.gmweb.routing.JoinPlan.Plan;
import com.gmweb.routing.JoinPlan.SidePlan;
import com.gmweb.service.FieldPolicyService;
import com.gmweb.security.AuthorizationService;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

/**
 * The single bounded-join executor: the stage that runs BUILDING (right side) and PROBING (left side) over an already
 * described plan (H06-BOUNDED-JOIN-EXECUTION R1, design R3 §2/§3/§4/§5).
 *
 * <p>The only inputs are an accepted {@link JoinPlanner} plan and the {@link JoinDescriber} result that proved its two
 * sides physically comparable. Nothing is re-parsed, re-planned, re-resolved or re-described here: both sides' frozen
 * mapping, actual SELECT projection, key order, source identity, dependency and the single {@code fields} evidence per
 * side are consumed exactly as they were produced. There is exactly one executor, no restricted-success branch and no
 * continuation.</p>
 *
 * <p>Both sides are read through {@code Session.openVerifiedCursor} with the frozen compile metadata, the frozen
 * expected result fields and an execution-layer guard, so the row query is dispatched at most once per side, the real
 * result descriptor is compared with the describe evidence before the first row, and cancellation, deadline,
 * authorization, version and policy drift are re-checked by the connector before the connection, before the dispatch
 * and after the open. The phases are serial: BUILDING holds only the right lease, PROBING only the left one, and the
 * handover review runs between the two leases, so no two leases overlap and the left side really has zero new lease,
 * open, dispatch and row query when the handover refuses. No {@code openCursor} or {@code read} fallback exists in this
 * class: a connector that cannot serve the verified cursor fails the plan.</p>
 *
 * <p>Every row is charged before it is used and before its dimension is judged, and reaching a cap is admitted while
 * one more row or byte fails - including the row that is really the cap+1-th, which stays in the scan count. Exactly
 * reaching a side's row cap is neither a failure nor a completion: the side still owes the bounded EOF probe, which is
 * the next {@code next()} call, answered either by {@code null} plus a confirmed complete read or by the cap+1-th row
 * that fails the plan. Reaching the caller's output limit is likewise not a truncation: the probe side keeps reading to
 * EOF so that "no further associated output" and "the input was complete" are both proven, and the first further
 * candidate output is what fails.</p>
 *
 * <p>Resources close in the order cursor then lease on every path, a close failure never overwrites a higher-priority
 * stable failure and never leaks driver detail, and the single terminal audit is written only after every taken
 * resource is closed and the terminal all-side dependency review passed. A failure or a cancellation carries no row at
 * all: {@link JoinExecuteFailure} has no row accessor, and {@link JoinExecuteResult} - the only type that has rows -
 * exists only for the single {@code COMPLETED}/{@code COMPLETE} terminal.</p>
 */
@Service
public class JoinExecutor {
  /**
   * The shared deadline/cancellation port's byte ceiling. The join slice does not charge row bytes into it: design
   * R3 §3.4 gives build, probe and output their own independent byte pools, and the accepted port is reused here only
   * for the one shared deadline and the caller cancellation flag it already owns.
   */
  static final int SHARED_BYTE_POOL = MultiTargetDescribeBudget.PREVIEW_RAW_BYTES;
  /** The only connector type this slice admits (design R3 §3.2 admission table). */
  static final String ADMITTED_CONNECTOR = "MYSQL";

  private static final ObjectMapper JSON = new ObjectMapper();

  private final DataConnectionService connections;
  private final DatasetCatalogService catalog;
  private final DatasetRoutingService routing;
  private final DatasetResultMapper results;
  private final DatasetAuthorization datasetAuthorization;
  private final AuthorizationService authorization;
  private final FieldPolicyService policies;
  private final DatasetFieldAccess access;
  private final JoinAudit audit;

  /** Single injection constructor: component discovery must have exactly one candidate. */
  public JoinExecutor(DataConnectionService connections, DatasetCatalogService catalog, DatasetRoutingService routing,
      DatasetResultMapper results, DatasetAuthorization datasetAuthorization, AuthorizationService authorization,
      FieldPolicyService policies, DatasetFieldAccess access, JoinAudit audit) {
    this.connections = connections;
    this.catalog = catalog;
    this.routing = routing;
    this.results = results;
    this.datasetAuthorization = datasetAuthorization;
    this.authorization = authorization;
    this.policies = policies;
    this.access = access;
    this.audit = audit;
  }

  /**
   * Runs one bounded join over an accepted plan and its accepted describe result. Exactly one response is published:
   * the returned {@link JoinExecuteResult} carries the rows of the single {@code COMPLETE} terminal, and every other
   * outcome leaves as a {@link JoinExecuteFailure} with one stable code, one side, one stage and the real call facts -
   * and with no row at all.
   */
  public JoinExecuteResult execute(Plan plan, JoinDescribeResult evidence, Duration window, AtomicBoolean cancelled) {
    return execute(plan, evidence, () -> budget(plan, window, cancelled), true);
  }

  JoinExecuteResult executeStarted(Plan plan, JoinDescribeResult evidence, MultiTargetDescribeBudget shared) {
    return execute(plan, evidence, () -> new JoinExecutionBudget(shared, plan.budget()), false);
  }

  private JoinExecuteResult execute(Plan plan, JoinDescribeResult evidence,
      Supplier<JoinExecutionBudget> createBudget, boolean recordStart) {
    Attempt attempt = new Attempt(plan, evidence);
    try {
      requireDescribed(plan, evidence, attempt);
      attempt.budget(createBudget.get());
    } catch (JoinExecuteFailure failure) {
      // The one failure exit: the code was adjudicated once and the single failed or cancelled terminal record is
      // written here - outside every other catch. Its own audit-store failure propagates unchanged.
      throw publish(failure, attempt);
    } catch (RuntimeException unexpected) {
      throw publish(attempt.refuse(Code.SOURCE_FAILED, attempt.inFlight(), JoinExecuteFailure.STAGE_EXECUTE, unexpected),
          attempt);
    }
    // The audit boundary of design R3 §5.3: both lifecycle writes sit outside the business normalization, so a store
    // failure of STARTED or of the COMPLETED terminal escapes as itself, is never answered with another terminal
    // record, and a finished result is never re-normalized after its success audit was published.
    if (recordStart) audit.started(attempt.facts());
    JoinExecuteResult result = runDescribed(plan, evidence, attempt);
    audit.terminal(JoinAudit.ACTION_COMPLETED, attempt.facts(), JoinRejection.NO_SIDE, "COMPLETE");
    return result;
  }

  /**
   * The business body of one execution attempt, normalized as a whole: the build, the handover, the probe and the
   * all-side terminal review, then the single success result. Every business failure leaves through exactly one
   * terminal record written by {@link #publish}; the success terminal is written by the caller, outside this
   * boundary, only after the row set was fully assembled with every resource already closed.
   */
  private JoinExecuteResult runDescribed(Plan plan, JoinDescribeResult evidence, Attempt attempt) {
    try {
      Review review = new Review(plan);
      Map<ByteBuffer, List<Map<String, Object>>> table = build(plan, evidence, attempt, review);
      handover(attempt, review);
      List<Map<String, Object>> rows = probe(plan, evidence, attempt, review, table);
      // The one terminal adjudication: both sides' facts are collected after every resource is closed and merged
      // with the absent in-flight candidate, so a null answer is the only shape a COMPLETE can follow.
      JoinExecuteFailure refused = adjudicateTerminal(attempt, review, null, null, null);
      if (refused != null) throw refused;
      Facts facts = attempt.facts();
      // Every resource is closed and the all-side review passed; the row set leaves here exactly once.
      return new JoinExecuteResult(plan.joinId(), JoinExecuteResult.STATE_COMPLETED, plan.joinType(),
          plan.outputLimit(), plan.columns(), rows, facts.outputRows(), facts.outputBytes(), facts.scannedBuildRows(),
          facts.scannedProbeRows(), JoinExecuteResult.COMPLETE, JoinExecuteResult.NOT_EXPORTABLE, facts);
    } catch (JoinExecuteFailure failure) {
      throw publish(failure, attempt);
    } catch (RuntimeException unexpected) {
      throw publish(attempt.refuse(Code.SOURCE_FAILED, attempt.inFlight(), JoinExecuteFailure.STAGE_EXECUTE, unexpected),
          attempt);
    }
  }

  /**
   * The only input shape this stage accepts: an accepted, frozen plan and the describe result of that very plan, both
   * sides really described, both key widths equal and non-empty and both compiled physical queries present. Anything
   * else is a stable contract refusal with zero external calls, so no repository read, lease, open or row query can be
   * reached by a plan whose evidence does not belong to it.
   */
  private static void requireDescribed(Plan plan, JoinDescribeResult evidence, Attempt attempt) {
    if (plan == null || !JoinContract.STATE_PLANNED.equals(plan.state()) || plan.left() == null
        || plan.right() == null || plan.left().physicalQuery() == null || plan.right().physicalQuery() == null
        || plan.left().keyFields().isEmpty()
        || plan.left().keyFields().size() != plan.right().keyFields().size()) {
      throw attempt.refuse(Code.CONTRACT_MISMATCH, null, JoinExecuteFailure.STAGE_EXECUTE, null);
    }
    if (evidence == null || !JoinDescribeResult.STATE_DESCRIBING.equals(evidence.state())
        || !plan.joinId().equals(evidence.joinId())
        || evidence.left().sideStatus() != JoinDescribeResult.SIDE_DESCRIBED
        || evidence.right().sideStatus() != JoinDescribeResult.SIDE_DESCRIBED
        || evidence.left().keys().size() != plan.left().keyFields().size()
        || evidence.right().keys().size() != plan.right().keyFields().size()) {
      throw attempt.refuse(Code.CONTRACT_MISMATCH, null, JoinExecuteFailure.STAGE_EXECUTE, null);
    }
    // The defensive second gate of design R3 §3.2: only the approved MySQL verified cursor is admitted, and the
    // refusal happens before a lease exists, so it costs zero dispatches and offers no fallback path.
    for (Side side : Side.values())
      if (!ADMITTED_CONNECTOR.equals(plan.side(side).connectionType()))
        throw attempt.refuse(Code.CURSOR_UNSUPPORTED, side, JoinExecuteFailure.STAGE_EXECUTE, null);
  }

  /**
   * One shared deadline and one cancellation flag for the whole execution, built from the smaller of both frozen
   * connection timeouts and the caller's window. Building it reads no configuration, so the budget cannot itself drift.
   */
  private static JoinExecutionBudget budget(Plan plan, Duration window, AtomicBoolean cancelled) {
    try {
      return new JoinExecutionBudget(JoinExecutionBudget.shared(window, plan.left().timeoutSeconds(),
          plan.right().timeoutSeconds(), SHARED_BYTE_POOL, cancelled), plan.budget());
    } catch (IllegalArgumentException unservable) {
      throw new JoinExecuteFailure(Code.CONTRACT_MISMATCH, plan == null ? "" : plan.joinId(), null,
          JoinExecuteFailure.STAGE_EXECUTE,
          new Facts(plan == null ? "" : plan.joinId(), 0L, 0L, 0L, 0L, 0, 0, 0, 0, 0, 0, 0, 0, List.of()), unservable);
    }
  }

  // ---------------------------------------------------------------- BUILDING (right side)

  /**
   * The build side: review, check, lease, one verified open, then a bounded row loop that charges every row before it
   * is used and inserts every non-null key into the hash table in build arrival order. A null or missing key value is
   * charged and then released without entering the table, because a null key matches nothing - not even another null.
   * Repeated keys are all kept: a one-to-many product is expanded during probing, never folded here.
   */
  private Map<ByteBuffer, List<Map<String, Object>>> build(Plan plan, JoinDescribeResult evidence, Attempt attempt,
      Review review) {
    Side side = Side.RIGHT;
    String stage = JoinExecuteFailure.STAGE_BUILD;
    SidePlan frozen = plan.side(side);
    KeySpec keys = keySpec(evidence, side, attempt);
    Map<String, FieldPolicyService.Decision> decisions = decisions(plan, side);
    Map<ByteBuffer, List<Map<String, Object>>> table = new HashMap<>();
    JoinExecutionBudget budget = attempt.budget();
    ConnectorSessions.Lease lease = null;
    QueryCursor cursor = null;
    Code candidate = null;
    Throwable cause = null;
    try {
      // The pre-lease gate sits inside the try so a boundary refusal flows into the same post-close adjudication
      // with its real side instead of escaping to a guessed one; no lease attempt is counted before it passes.
      guard(budget, attempt, review, side, JoinExecuteFailure.STAGE_OPEN);
      attempt.leased(side);
      lease = lease(frozen, side, attempt);
      guard(budget, attempt, review, side, JoinExecuteFailure.STAGE_OPEN);
      attempt.opening(side);
      cursor = open(plan, evidence, frozen, side, lease, attempt, review);
      attempt.dispatched(side);
      while (true) {
        guard(budget, attempt, review, side, stage);
        Map<String, Object> raw = next(cursor, side, stage, attempt);
        if (raw == null) break;
        // Facts before decisions: the row counts as scanned the moment the cursor returned it, so a row that is really
        // the cap+1-th is still charged; the source is then reviewed again before the row is used, and only afterwards
        // are the normalized row bytes and the encoded key bytes charged and the two dimensions judged.
        attempt.chargeBuildRow();
        review.compare(side);
        Map<String, Object> logical = translate(plan, side, raw, decisions);
        byte[] key = encodeKey(keys, raw, side, stage, attempt);
        attempt.chargeBuildBytes(bytes(logical, side, stage, attempt) + (key == null ? 0 : key.length));
        if (attempt.buildOver()) throw attempt.refuse(Code.BUDGET, side, stage, null);
        if (key != null) table.computeIfAbsent(ByteBuffer.wrap(key), absent -> new ArrayList<>()).add(logical);
      }
      if (!cursor.confirmsCompleteRead()) throw attempt.refuse(Code.INPUT_INCOMPLETE, side, stage, null);
      attempt.exhausted(side);
    } catch (Refusal refusal) {
      attempt.dispatchFact(dispatchedFact(refusal), side);
      candidate = refusal.code();
      cause = refusal;
    } catch (JoinExecuteFailure failure) {
      attempt.dispatchFact(dispatchedFact(failure), side);
      candidate = failure.reason();
      cause = failure;
    } catch (VerifiedCursorException typed) {
      attempt.dispatchFact(typed.rowQueryDispatched(), side);
      candidate = typed.reason() == VerifiedCursorException.Reason.SCHEMA_DRIFT ? Code.SCHEMA_DRIFT
          : typed.reason() == VerifiedCursorException.Reason.UNSUPPORTED ? Code.CURSOR_UNSUPPORTED
              : Code.SOURCE_FAILED;
      cause = typed;
    } catch (Exception failure) {
      candidate = Code.SOURCE_FAILED;
      cause = failure;
    } finally {
      // Cursor before lease, always; a close failure is an ordinary source failure only while no higher-priority fact
      // exists, so it never overwrites a cancellation, a timeout, a budget or a drift.
      Throwable closed = close(cursor);
      if (closed != null && candidate == null) {
        candidate = Code.SOURCE_FAILED;
        cause = closed;
      }
      Throwable released = close(lease);
      if (released != null && candidate == null) {
        candidate = Code.SOURCE_FAILED;
        cause = released;
      }
    }
    if (candidate != null) throw adjudicateTerminal(attempt, review, candidate, side, cause);
    return table;
  }

  /**
   * The one terminal adjudication of design R3 §5.2, run only after every resource this attempt took is already
   * closed: the in-flight candidate - the failure a stage caught, or none when both sides read to EOF - and both
   * sides' terminal facts are collected independently (an unopened and an already EXHAUSTED side included, and one
   * side's ordinary store failure never stops the other side's review) and merged exactly once by strict priority.
   * A strictly higher fact wins with the drifted side's own identity and the terminal stage; an equal or lower one
   * never overwrites the candidate, so without a new fact the original side, stage and code stand. The shared
   * boundary's final observable cancellation and deadline are collected once more after both sides' dependency
   * facts - unconditionally, before a success candidate may pass, so a flag that became visible inside the last
   * terminal dependency read is published as the cancellation or timeout it is instead of a COMPLETE - and the
   * remaining overlap is judged last inside {@code Attempt.refuse}, from the same final observable state. Nothing
   * here re-leases, re-dispatches, re-describes or re-plans, no resource is closed twice, and no audit record is
   * written inside the business adjudication.
   *
   * @return the single failure of the attempt; {@code null} only for the fully read plan with no fact at all
   */
  private static JoinExecuteFailure adjudicateTerminal(Attempt attempt, Review review, Code candidate, Side side,
      Throwable cause) {
    String candidateStage = attempt.currentStage();
    TerminalFact won = null;
    for (Side terminalSide : List.of(Side.RIGHT, Side.LEFT)) {
      TerminalFact fact = terminalFact(attempt, review, terminalSide);
      if (fact != null && (won == null || JoinExecuteFailure.outranks(fact.code(), won.code()))) won = fact;
    }
    // The unconditional final shared-boundary read: collected after both sides' dependency facts and merged by the
    // same strict priority, so a cancellation or deadline that became visible inside the last terminal dependency
    // read blocks the success candidate exactly like it upgrades a failure candidate.
    TerminalFact boundary = finalBoundaryFact(attempt);
    if (boundary != null && (won == null || JoinExecuteFailure.outranks(boundary.code(), won.code()))) won = boundary;
    if (won != null && (candidate == null || JoinExecuteFailure.outranks(won.code(), candidate)))
      return attempt.refuse(won.code(), won.side(), JoinExecuteFailure.STAGE_TERMINAL, won.cause());
    if (candidate == null) return null;
    return attempt.refuse(candidate, side, candidateStage, cause);
  }

  /**
   * One side's terminal facts: the shared budget's cancellation and deadline first, then the frozen-versus-live
   * dependency comparison. Every refusal of this side becomes a fact instead of escaping, so the collection always
   * covers both sides and one side's ordinary store failure never hides the other side's higher-priority fact.
   */
  private static TerminalFact terminalFact(Attempt attempt, Review review, Side side) {
    try {
      guard(attempt.budget(), attempt, review, side, JoinExecuteFailure.STAGE_TERMINAL);
      return null;
    } catch (Refusal refused) {
      return new TerminalFact(refused.code(), side, refused);
    } catch (JoinExecuteFailure crossing) {
      return new TerminalFact(crossing.reason(), side, crossing);
    }
  }

  /**
   * The shared boundary's final observable state: the caller's cancellation above a crossed deadline, read after
   * both sides' terminal dependency facts are collected and before any success may pass. A flag that was set - or a
   * deadline that was crossed - while the last terminal dependency read was in flight is a fact of the whole attempt
   * rather than of one side, so it carries no side and no cause, and the attribution never guesses the side of the
   * last lease: the per-side crossings that a guarded boundary did observe are already facts with their real side.
   * Reading the flags here is what keeps a late cancellation or a late deadline from being published as a COMPLETE
   * the attempt no longer stands behind.
   */
  private static TerminalFact finalBoundaryFact(Attempt attempt) {
    if (attempt.budget().cancelled()) return new TerminalFact(Code.CANCELLED, null, null);
    if (attempt.budget().deadlineCrossed()) return new TerminalFact(Code.TIMEOUT, null, null);
    return null;
  }

  /** One dependency fact of the terminal review: the stable code, the side that showed it and its own refusal. */
  private record TerminalFact(Code code, Side side, Throwable cause) {}

  /**
   * The BUILDING to PROBING handover (design R3 §3.2 step 7). Both frozen dependencies - including the right side that
   * was just closed - are compared with the live system before the left side takes any lease at all, so a re-bind or a
   * revocation that happened while the right side was building is refused here with the left side's new lease, open,
   * dispatch and row query all still zero. The side that raised the refusal keeps its own identity: the just-closed
   * right side is reviewed first because its close-time facts are what this boundary exists to discover, so when a
   * global fact (a removed grant, for example) shows on both sides the closed side is the deterministic attribution;
   * a left-side-only change is still refused as LEFT. The refusal is then merged once with both sides' remaining
   * facts, and only a strictly higher terminal fact wins with its real side.
   */
  private static void handover(Attempt attempt, Review review) {
    for (Side side : List.of(Side.RIGHT, Side.LEFT)) {
      try {
        guard(attempt.budget(), attempt, review, side, JoinExecuteFailure.STAGE_PROBE);
        review.compare(side);
      } catch (Refusal refused) {
        throw adjudicateTerminal(attempt, review, refused.code(), side, refused);
      }
    }
  }

  // ---------------------------------------------------------------- PROBING (left side)

  /**
   * The probe side: review, check, lease, one verified open, then the same bounded row loop plus the association. The
   * current bucket is always exhausted before the next probe row is read, and the output window is a hard ceiling
   * rather than a page size: once it is exactly full, reading continues so that "no further associated output" and
   * "the probe input was complete" are both proven, and the first further candidate output row - the limit+1-th - is the
   * single {@code JOIN_BUDGET} failure. A refused candidate is neither serialized nor committed and never enters the
   * output facts.
   */
  private List<Map<String, Object>> probe(Plan plan, JoinDescribeResult evidence, Attempt attempt, Review review,
      Map<ByteBuffer, List<Map<String, Object>>> table) {
    Side side = Side.LEFT;
    String stage = JoinExecuteFailure.STAGE_PROBE;
    JoinType type = plan.joinType();
    SidePlan frozen = plan.side(side);
    KeySpec keys = keySpec(evidence, side, attempt);
    Map<String, FieldPolicyService.Decision> decisions = decisions(plan, side);
    JoinExecutionBudget budget = attempt.budget();
    List<Map<String, Object>> rows = new ArrayList<>();
    ConnectorSessions.Lease lease = null;
    QueryCursor cursor = null;
    Code candidate = null;
    Throwable cause = null;
    try {
      // The same pre-lease gate inside the try as the build side: the boundary refusal keeps its real side.
      guard(budget, attempt, review, side, JoinExecuteFailure.STAGE_OPEN);
      attempt.leased(side);
      lease = lease(frozen, side, attempt);
      guard(budget, attempt, review, side, JoinExecuteFailure.STAGE_OPEN);
      attempt.opening(side);
      cursor = open(plan, evidence, frozen, side, lease, attempt, review);
      attempt.dispatched(side);
      while (true) {
        guard(budget, attempt, review, side, stage);
        Map<String, Object> raw = next(cursor, side, stage, attempt);
        if (raw == null) break;
        // The same fact-before-decision order as the build side: the fetched row is charged as scanned, the source is
        // reviewed again before it is matched, and only then are its normalized bytes charged and the dimension judged.
        attempt.chargeProbeRow();
        review.compare(side);
        Map<String, Object> logical = translate(plan, side, raw, decisions);
        attempt.chargeProbeBytes(bytes(logical, side, stage, attempt));
        if (attempt.probeOver()) throw attempt.refuse(Code.BUDGET, side, stage, null);
        byte[] key = encodeKey(keys, raw, side, stage, attempt);
        List<Map<String, Object>> matches = key == null ? null : table.get(ByteBuffer.wrap(key));
        if (matches == null || matches.isEmpty()) {
          if (type == JoinType.LEFT) commit(plan, attempt, review, rows, logical, null);
          continue;
        }
        for (Map<String, Object> match : matches) commit(plan, attempt, review, rows, logical, match);
      }
      if (!cursor.confirmsCompleteRead()) throw attempt.refuse(Code.INPUT_INCOMPLETE, side, stage, null);
      attempt.exhausted(side);
    } catch (Refusal refusal) {
      attempt.dispatchFact(dispatchedFact(refusal), side);
      candidate = refusal.code();
      cause = refusal;
    } catch (JoinExecuteFailure failure) {
      attempt.dispatchFact(dispatchedFact(failure), side);
      candidate = failure.reason();
      cause = failure;
    } catch (VerifiedCursorException typed) {
      attempt.dispatchFact(typed.rowQueryDispatched(), side);
      candidate = typed.reason() == VerifiedCursorException.Reason.SCHEMA_DRIFT ? Code.SCHEMA_DRIFT
          : typed.reason() == VerifiedCursorException.Reason.UNSUPPORTED ? Code.CURSOR_UNSUPPORTED
              : Code.SOURCE_FAILED;
      cause = typed;
    } catch (Exception failure) {
      candidate = Code.SOURCE_FAILED;
      cause = failure;
    } finally {
      Throwable closed = close(cursor);
      if (closed != null && candidate == null) {
        candidate = Code.SOURCE_FAILED;
        cause = closed;
      }
      Throwable released = close(lease);
      if (released != null && candidate == null) {
        candidate = Code.SOURCE_FAILED;
        cause = released;
      }
    }
    if (candidate != null) throw adjudicateTerminal(attempt, review, candidate, side, cause);
    return rows;
  }

  /**
   * One candidate output row. The hard ceiling is asked before anything is serialized or charged, so the limit+1-th
   * candidate is refused without entering the output facts; an admitted row is mapped in the frozen column order, its
   * source side's dependency is reviewed once more right before the commit, and its serialized size is charged against
   * the output byte pool. A LEFT join's unmatched row carries an explicit JSON null for every right column and never
   * overwrites a left value.
   */
  private void commit(Plan plan, Attempt attempt, Review review, List<Map<String, Object>> rows,
      Map<String, Object> left, Map<String, Object> right) {
    JoinExecutionBudget budget = attempt.budget();
    if (budget.outputFull())
      throw attempt.refuse(Code.BUDGET, Side.LEFT, JoinExecuteFailure.STAGE_PROBE, null);
    Map<String, Object> row = new LinkedHashMap<>();
    for (OutputColumn column : plan.columns()) {
      Map<String, Object> source = column.side() == Side.LEFT ? left : right;
      row.put(column.identity(), source == null ? null : source.get(column.logicalName()));
    }
    guard(budget, attempt, review, Side.LEFT, JoinExecuteFailure.STAGE_PROBE);
    long size = bytes(row, Side.LEFT, JoinExecuteFailure.STAGE_PROBE, attempt);
    if (budget.exceedsOutputBytes(size))
      throw attempt.refuse(Code.BUDGET, Side.LEFT, JoinExecuteFailure.STAGE_PROBE, null);
    budget.chargeOutputRow(size);
    attempt.chargedOutput(size);
    rows.add(row);
  }

  // ---------------------------------------------------------------- shared execution steps

  /** The key specification of one side, built only from the columns describe proved to be in that side's real SELECT. */
  private static KeySpec keySpec(JoinDescribeResult evidence, Side side, Attempt attempt) {
    try {
      return JoinKeyCodec.of(evidence.side(side));
    } catch (IllegalArgumentException refused) {
      throw attempt.refuse(Code.CONTRACT_MISMATCH, side, JoinExecuteFailure.STAGE_EXECUTE, refused);
    }
  }

  /**
   * The per-side output field policy, decided once from the same shared port the plan and the dependency review use. A
   * masked value is masked exactly like the accepted read paths; a key field can never be masked here because the planner
   * already refused such a key, and the terminal review refuses a policy change that happened during the execution.
   */
  private Map<String, FieldPolicyService.Decision> decisions(Plan plan, Side side) {
    String resource = access.resource(plan.side(side).datasetId());
    Map<String, FieldPolicyService.Decision> decisions = new LinkedHashMap<>();
    for (String logical : plan.side(side).projection())
      decisions.put(logical, policies.decide(resource, logical, FieldPolicyService.Action.VIEW));
    return decisions;
  }

  /** The side's cursor lease; the attempt is counted before the call, so a refused acquisition stays one real attempt. */
  private ConnectorSessions.Lease lease(SidePlan frozen, Side side, Attempt attempt) {
    try {
      return connections.lease(frozen.dependency().connectionId());
    } catch (Exception failure) {
      throw attempt.refuse(Code.SOURCE_FAILED, side, JoinExecuteFailure.STAGE_OPEN, failure);
    }
  }

  /**
   * The one verified row query of this side, compiled strictly from the frozen read request and the frozen describe
   * evidence, with the execution-layer guard handed to the connector. The compile metadata are exactly the columns the
   * describe call really returned and the expected result fields exactly the frozen SELECT projection in order, so the
   * connector's own descriptor comparison is a real check of the frozen evidence. A session that answers no cursor broke
   * the verified-cursor contract and is an ordinary source failure.
   */
  private QueryCursor open(Plan plan, JoinDescribeResult evidence, SidePlan frozen, Side side,
      ConnectorSessions.Lease lease, Attempt attempt, Review review) throws Exception {
    ReadRequest request = frozen.physicalQuery();
    QueryCursor cursor = lease.session().openVerifiedCursor(request, evidence.side(side).columns(),
        resultFields(evidence, side, request), () -> guard(attempt.budget(), attempt, review, side,
            JoinExecuteFailure.STAGE_OPEN));
    if (cursor == null) throw new IllegalStateException("验证游标会话未返回游标");
    return cursor;
  }

  /**
   * The expected result fields of one side: the frozen SELECT projection, in order, each one resolved to the very column
   * the single describe call proved. A projection column the evidence does not contain is missing evidence and is
   * refused here rather than handed to the connector as a guessed descriptor.
   */
  private static List<Field> resultFields(JoinDescribeResult evidence, Side side, ReadRequest request) {
    Map<String, Field> byName = new HashMap<>();
    for (Field column : evidence.side(side).columns()) byName.put(column.name(), column);
    List<Field> expected = new ArrayList<>();
    for (String name : request.fields()) {
      Field column = byName.get(name);
      if (column == null) throw new IllegalArgumentException("描述证据缺少投影列");
      expected.add(column);
    }
    return List.copyOf(expected);
  }

  /**
   * One row fetch. A source failure here is this side's ordinary source failure - never an incompleteness conclusion and
   * never a budget fact - and the returned {@code null} is the only EOF evidence a statement-scoped cursor gives: the
   * last row being returned is not a proof, and neither is a page boundary inside the driver.
   */
  private Map<String, Object> next(QueryCursor cursor, Side side, String stage, Attempt attempt) {
    try {
      return cursor.next();
    } catch (Exception failure) {
      throw attempt.refuse(Code.SOURCE_FAILED, side, stage, failure);
    }
  }

  /**
   * One logical row of one side: each projected field keeps the normalized value of its own frozen physical column and a
   * masked field is masked exactly like the accepted read paths. The physical row is the describe-verified mapping, so
   * no value is re-derived, converted or guessed here.
   */
  private Map<String, Object> translate(Plan plan, Side side, Map<String, Object> raw,
      Map<String, FieldPolicyService.Decision> decisions) {
    Map<String, Object> row = new LinkedHashMap<>();
    for (String logical : plan.side(side).projection()) {
      FieldPolicyService.Decision decision = decisions.get(logical);
      if (decision == null || !decision.allowed()) continue;
      String physical = plan.side(side).fieldMapping().get(logical);
      if (physical == null) continue;
      Object value = raw.get(physical);
      if (decision.masked() && value != null) value = policies.mask(value.toString(), decision.maskPattern());
      row.put(logical, value);
    }
    return row;
  }

  /**
   * The encode boundary of design R3 §4: a value that does not fit the channel the describe stage admitted for its
   * own column - a described STRING key answered with an Integer, and the like - is the stable
   * {@code JOIN_CONTRACT_MISMATCH} of this side and stage, never an ordinary source failure, and no value or driver
   * text is leaked into the failure. Only the codec's own {@code IllegalArgumentException} is translated here, so an
   * arbitrary runtime failure elsewhere stays on the ordinary path.
   */
  private static byte[] encodeKey(KeySpec keys, Map<String, Object> row, Side side, String stage, Attempt attempt) {
    try {
      return JoinKeyCodec.encode(keys, row);
    } catch (IllegalArgumentException mismatch) {
      throw attempt.refuse(Code.CONTRACT_MISMATCH, side, stage, mismatch);
    }
  }

  /**
   * UTF-8 length of one serialized row: the same content-byte accounting domain as the accepted read budgets, and a
   * locally built row of already-normalized values is serializable by construction.
   */
  private static long bytes(Map<String, Object> row, Side side, String stage, Attempt attempt) {
    try {
      return JSON.writeValueAsBytes(row).length;
    } catch (Exception unserializable) {
      throw attempt.refuse(Code.CONTRACT_MISMATCH, side, stage, unserializable);
    }
  }

  /** Closes one cursor exactly once; the failure is returned, never swallowed, and never blocks the lease close. */
  private static Throwable close(QueryCursor cursor) {
    if (cursor == null) return null;
    try {
      cursor.close();
      return null;
    } catch (Exception failure) {
      return failure;
    }
  }

  /** Releases one lease after its cursor; a lease release failure is treated exactly like a cursor close failure. */
  private static Throwable close(ConnectorSessions.Lease lease) {
    if (lease == null) return null;
    try {
      lease.close();
      return null;
    } catch (Exception failure) {
      return failure;
    }
  }

  /**
   * The pre-call and pre-charge gate of one side: the shared budget answers cancellation before a crossed deadline, and
   * the dependency review compares the frozen dependency with the live system right afterwards. Both are re-adjudicated
   * here so the code, side and facts travel together and the crossing is attributed to the side whose boundary it is.
   */
  private static void guard(JoinExecutionBudget budget, Attempt attempt, Review review, Side side, String stage) {
    attempt.stage(stage);
    try {
      budget.check();
    } catch (MultiTargetRejection crossing) {
      throw attempt.refuse(crossing.reason() == MultiTargetRejection.Code.CANCELLED ? Code.CANCELLED : Code.TIMEOUT,
          side, stage, crossing);
    }
    review.compare(side);
  }

  /**
   * The current open's dispatch fact as the connector layer reports it: a guard refusal keeps the guard exception's
   * identity, message and cause untouched and rides the fact as the most recently appended suppressed
   * {@link VerifiedCursorException}. Only the suppressed markers of this very failure are read - the cause chain is
   * never walked - so a reused exception answers with this open's marker instead of an older one.
   */
  private static boolean dispatchedFact(Throwable failure) {
    Throwable[] markers = failure.getSuppressed();
    for (int index = markers.length - 1; index >= 0; index--)
      if (markers[index] instanceof VerifiedCursorException fact) return fact.rowQueryDispatched();
    return false;
  }

  // ---------------------------------------------------------------- failure and terminal publication

  /**
   * The single terminal record of a failed or cancelled attempt, written after every taken resource is closed. A failure
   * publishes exactly one failed, cancelled or rejected terminal, a success exactly one completed terminal, and an
   * audit-store failure propagates as itself instead of producing a second terminal.
   */
  private JoinExecuteFailure publish(JoinExecuteFailure failure, Attempt attempt) {
    audit.terminal(actionOf(failure.reason()), attempt.facts(), failure.failedSideText(), failure.code());
    return failure;
  }

  private static String actionOf(Code code) {
    // The action is the same source as the failure's own state (JoinExecuteFailure.Code.state): a cancellation audits
    // as cancelled and every other execution-time failure as failed - an execution-time contract mismatch included.
    // The rejected action belongs to the planning and describe stages, which write it through JoinAudit.rejected.
    return switch (code) {
      case CANCELLED -> JoinAudit.ACTION_CANCELLED;
      default -> JoinAudit.ACTION_FAILED;
    };
  }

  /**
   * The execution-layer guard handed to {@code openVerifiedCursor}. The connector runs it before the connection, before
   * the row query and after the open, and it rethrows this refusal untouched, so a cancellation, deadline or dependency
   * change observed at the connector's own boundary keeps its own code instead of being rewritten as an open failure,
   * and the open's typed zero-or-one dispatch fact rides along for the attempt to record truthfully.
   */
  private static final class Refusal extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final Code code;

    Refusal(Code code, Throwable cause) {
      // No stack trace: this is a control-flow signal, and the cause is the stable failure it carries, never a new
      // one. Suppression stays enabled because the connector rides this open's typed zero-or-one dispatch fact as a
      // suppressed VerifiedCursorException (the H05 verified-cursor contract); disabling it would silently rewrite a
      // real dispatch into a zero.
      super(null, cause, true, false);
      this.code = code;
    }

    Code code() { return code; }
  }

  /**
   * The per-side dependency comparison, reusing the accepted describe-stage guard: it only compares the frozen plan with
   * the live catalogue, resolution, connection, authorization and policy stamp, and never re-plans, re-describes or
   * replaces a frozen fact. Its stable codes are translated one-to-one; an ordinary store failure stays an ordinary
   * source failure and is never published as a revocation or a drift the source never showed.
   */
  private final class Review {
    private final JoinDependencyGuard delegate;

    Review(Plan plan) {
      this.delegate = new JoinDependencyGuard(plan, catalog, routing, results, connections, datasetAuthorization,
          authorization);
    }

    void compare(Side side) {
      try {
        delegate.verify(side);
      } catch (JoinDescribeFailure refused) {
        throw new Refusal(translate(refused.reason()), refused);
      } catch (RuntimeException failure) {
        throw new Refusal(Code.SOURCE_FAILED, failure);
      }
    }

    private static Code translate(JoinDescribeFailure.Code code) {
      return switch (code) {
        case REBINDED -> Code.REBINDED;
        case REVOKED -> Code.REVOKED;
        case CANCELLED -> Code.CANCELLED;
        case TIMEOUT -> Code.TIMEOUT;
        case BUDGET -> Code.BUDGET;
        default -> Code.SOURCE_FAILED;
      };
    }
  }

  /**
   * One execution attempt's real facts. The describe calls this slice inherited are cumulative and never rewritten, a
   * lease attempt is counted before the acquisition, a dispatch is counted only when the row query really reached the
   * source, a scanned row is counted before its dimension is judged and an output row is counted only once it was really
   * committed. A side that never entered the row phase keeps its own real lease and dispatch facts and stays
   * {@code NOT_RUN} in the vocabulary of design R3 §3.1.
   */
  private static final class Attempt {
    private final String joinId;
    private final long leftQuestion;
    private final long leftVersion;
    private final long rightQuestion;
    private final long rightVersion;
    private final int fieldsCalls;
    private final int describedLeaseAttempts;
    private final Map<Side, Integer> leases = new EnumMap<>(Side.class);
    private final Map<Side, Integer> dispatches = new EnumMap<>(Side.class);
    private final Map<Side, Integer> rowQueries = new EnumMap<>(Side.class);
    private final Map<Side, String> statuses = new EnumMap<>(Side.class);
    private JoinExecutionBudget budget;
    private String currentStage = JoinExecuteFailure.STAGE_EXECUTE;
    private Side inFlight = Side.RIGHT;
    private long buildRows;
    private long buildBytes;
    private long probeRows;
    private long probeBytes;
    private long outputRows;
    private long outputBytes;

    Attempt(Plan plan, JoinDescribeResult evidence) {
      this.joinId = plan == null || plan.joinId() == null ? "" : plan.joinId();
      this.leftQuestion = plan == null || plan.left() == null ? 0L : plan.left().questionId();
      this.leftVersion = plan == null || plan.left() == null ? 0L : plan.left().questionVersion();
      this.rightQuestion = plan == null || plan.right() == null ? 0L : plan.right().questionId();
      this.rightVersion = plan == null || plan.right() == null ? 0L : plan.right().questionVersion();
      this.fieldsCalls = evidence == null ? 0 : evidence.fieldsCalls();
      this.describedLeaseAttempts = evidence == null ? 0 : evidence.leaseAttempts();
      // Both sides really are DESCRIBED when this stage starts, and that is the status a side keeps when it never gets
      // a lease - a handover refusal must show a described left side with zero lease, open, dispatch and row query.
      for (Side side : Side.values())
        statuses.put(side, evidence == null || evidence.side(side) == null ? JoinExecuteFailure.SIDE_NOT_RUN
            : evidence.side(side).sideStatus());
    }

    void budget(JoinExecutionBudget budget) { this.budget = budget; }

    JoinExecutionBudget budget() { return budget; }

    /** The last boundary this attempt actually crossed, so a caught failure keeps its own stage. */
    void stage(String stage) { this.currentStage = stage; }

    String currentStage() { return currentStage; }

    void leased(Side side) { leases.merge(side, 1, Integer::sum); inFlight = side; }

    void opening(Side side) {
      statuses.put(side, JoinExecuteFailure.SIDE_OPEN);
      inFlight = side;
    }

    void dispatched(Side side) {
      dispatches.merge(side, 1, Integer::sum);
      rowQueries.merge(side, 1, Integer::sum);
      statuses.put(side, JoinExecuteFailure.SIDE_READING);
      inFlight = side;
    }

    /** The connector's own typed dispatch fact, used when the open failed instead of returning a cursor. */
    void dispatchFact(boolean dispatched, Side side) {
      if (!dispatched) return;
      dispatches.merge(side, 1, Integer::sum);
      rowQueries.merge(side, 1, Integer::sum);
    }

    void exhausted(Side side) { statuses.put(side, JoinExecuteFailure.SIDE_EXHAUSTED); }

    void chargeBuildRow() { buildRows++; budget.chargeBuildRow(); }

    void chargeBuildBytes(long size) { buildBytes += size; budget.chargeBuildBytes(size); }

    void chargeProbeRow() { probeRows++; budget.chargeProbeRow(); }

    void chargeProbeBytes(long size) { probeBytes += size; budget.chargeProbeBytes(size); }

    void chargedOutput(long size) { outputRows++; outputBytes += size; }

    boolean buildOver() { return budget.buildRowsOver() || budget.buildBytesOver(); }

    boolean probeOver() { return budget.probeRowsOver() || budget.probeBytesOver(); }

    Side inFlight() { return inFlight; }

    /**
     * The one failure of this attempt, adjudicated once against the overlapping cancellation and deadline facts: a
     * cancellation outranks a crossed deadline, the deadline outranks the budget, the budget outranks a re-bind or a
     * revocation, those outrank an incomplete input and the ordinary failures come last. A side that had really entered
     * the row phase is marked failed or cancelled; a side that never entered it keeps its real status.
     */
    JoinExecuteFailure refuse(Code candidate, Side side, String stage, Throwable cause) {
      Code code = budget == null ? candidate : JoinExecuteFailure.adjudicate(candidate, budget.cancelled(),
          budget.deadlineCrossed());
      if (side != null) {
        String current = statuses.get(side);
        if (!JoinExecuteFailure.SIDE_EXHAUSTED.equals(current))
          statuses.put(side, code == Code.CANCELLED ? JoinExecuteFailure.SIDE_CANCELLED
              : JoinExecuteFailure.SIDE_FAILED);
      }
      return JoinExecuteFailure.of(code, joinId, side, stage, facts(), cause);
    }

    /** The cumulative facts of this attempt: the inherited describe calls plus this stage's own call and row facts. */
    Facts facts() {
      List<SideFacts> sides = new ArrayList<>(2);
      for (Side side : Side.values())
        sides.add(new SideFacts(side, statuses.get(side), leases.getOrDefault(side, 0),
            dispatches.getOrDefault(side, 0), rowQueries.getOrDefault(side, 0),
            side == Side.RIGHT ? buildRows : probeRows));
      int leaseAttempts = describedLeaseAttempts;
      int dispatchTotal = 0;
      int rowQueryTotal = 0;
      for (Integer count : leases.values()) leaseAttempts += count;
      for (Integer count : dispatches.values()) dispatchTotal += count;
      for (Integer count : rowQueries.values()) rowQueryTotal += count;
      return new Facts(joinId, leftQuestion, leftVersion, rightQuestion, rightVersion, fieldsCalls, leaseAttempts,
          dispatchTotal, rowQueryTotal, buildRows, probeRows, outputRows, outputBytes, sides);
    }
  }
}
