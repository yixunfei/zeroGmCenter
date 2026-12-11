package com.gmweb.routing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.datasource.VerifiedCursorException;
import com.gmweb.routing.MultiTargetContract.MultiTargetReadRequest;
import com.gmweb.routing.MultiTargetDescribeResult.ColumnEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.MultiTargetReadResult.TargetReadState;
import com.gmweb.routing.MultiTargetReadResult.TargetReadSummary;
import com.gmweb.routing.MultiTargetRejection.Code;
import com.gmweb.routing.RoutingContract.FieldMapping;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.FieldPolicyService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Service;

/**
 * Bounded single-shot execution preview of an explicitly planned multi-target read
 * (H05-MULTI-TARGET-READ-EXECUTION R2, design r6 闁?.3/闁?.5/闁?.1/闁?).
 *
 * <p>The runner plans once and reuses the accepted planner facts and the accepted describe evidence: it never
 * re-plans, never re-fetches {@code fields} and never re-selects a target. Targets are processed serially in
 * {@code ordinal} order, each one through {@code Session.openVerifiedCursor} with its frozen compile metadata and
 * {@code expectedResultFields}; the first row comparison, the guard and the resource closing are the verified
 * cursor's own contract. Every row passes the existing type-faithful normalization and the existing field policy
 * and masking boundary, carries {@code __gm_target} and is closed with its lease before the next target starts.
 * A narrow {@link MultiTargetDependencyGuard} compares the live catalogue and resolution with the frozen plan before
 * every newly read target, after every returned row and once more for the whole plan before the batch is handed out;
 * it only compares and never rebuilds the plan.</p>
 *
 * <p>The batch is one-shot: it supports no cross-request continuation for the same {@code planId}, never claims a
 * complete read and is never exportable. The caller's {@code limit} is the plan-level output limit of the single
 * batch, not a per-target quota, and the raw scan budget is independent of it. {@code hasMore} is true only when a
 * real probe row was fetched and then discarded with its cursor; {@code hasMore=false} is only reported after every
 * remaining target was really opened and excluded. Any required-target failure fails the whole plan; the response then
 * carries no rows. Every external call, row fetch, mapping and the batch commit run under the shared deadline, the
 * caller cancellation and the byte budgets, and the single terminal record is written only after every taken resource
 * is closed and the last dependency, cancellation and deadline review passed.</p>
 *
 * <p>H05-READ-GUARD-01 (R3) closes the last exception exits of that contract: an execution collaborator - the
 * field-policy store read by {@link #decisions(Plan)}, a target read, or the final all-dependency review - that fails
 * with an ordinary runtime exception instead of a domain rejection is normalized once (see {@link #executeRead}) and
 * adjudicated by the same priority rule, so the plan still gets exactly one terminal record that truthfully keeps the
 * describe, lease, dispatch, row-query and scanned facts that already happened. Nothing beyond {@code RuntimeException}
 * is caught, the original cause is kept for internal triage while the caller-visible failure text stays the fixed
 * message of its stable code.</p>
 *
 * <p>H05-READ-AUDIT-02 (R4) keeps the success terminal audit outside that normalization as well: when the
 * {@link MultiTargetAudit} write of the restricted-success terminal itself fails with a runtime exception, that
 * original exception leaves this runner as itself - never {@code SOURCE_FAILED}, never a second failed terminal - so
 * a plan whose execution succeeded is never reported as a failed plan because its audit store was unavailable. The
 * missed terminal is not retried or rewritten here.</p>
 */
@Service
public class MultiTargetReadRunner {
  /** The raw byte pool of an execution preview: describe evidence bytes and normalized row bytes share it. */
  static final int RAW_BYTE_POOL = MultiTargetDescribeBudget.PREVIEW_RAW_BYTES;

  private final MultiTargetPlanner planner;
  private final MultiTargetDescriber describer;
  private final DataConnectionService connections;
  private final MultiTargetAudit audit;
  private final DatasetCatalogService catalog;
  private final DatasetRoutingService routing;
  private final DatasetResultMapper results;
  private final DatasetAuthorization datasetAuthorization;
  private final AuthorizationService authorization;
  private final FieldPolicyService policies;
  private final DatasetFieldAccess access;
  private final ObjectMapper json;
  private final MultiTargetPreviewSessions sessions;
  private final MultiTargetPageExecutor executor;

  public MultiTargetReadRunner(MultiTargetPlanner planner, MultiTargetDescriber describer,
      DataConnectionService connections, MultiTargetAudit audit, DatasetCatalogService catalog,
      DatasetRoutingService routing, DatasetResultMapper results, DatasetAuthorization datasetAuthorization,
      AuthorizationService authorization, FieldPolicyService policies, DatasetFieldAccess access, ObjectMapper json,
      MultiTargetPreviewSessions sessions) {
    this.planner = planner;
    this.describer = describer;
    this.connections = connections;
    this.audit = audit;
    this.catalog = catalog;
    this.routing = routing;
    this.results = results;
    this.datasetAuthorization = datasetAuthorization;
    this.authorization = authorization;
    this.policies = policies;
    this.access = access;
    this.json = json;
    this.sessions = sessions;
    this.executor = new MultiTargetPageExecutor(connections, audit, sessions, policies);
  }

  /**
   * Runs one bounded preview batch. The shared deadline starts once here and covers the describe reuse and every
   * row fetch; it is never reset by a probe or a page boundary. A successful batch is a restricted preview: the
   * single terminal audit is written with the real call facts and never claims a complete read.
   */
  public MultiTargetReadResult preview(MultiTargetReadRequest request, Duration window, AtomicBoolean cancelled) {
    requireMode(request);
    Plan plan = planner.plan(request);
    MultiTargetDescribeBudget shared = describer.budget(plan, window, RAW_BYTE_POOL, cancelled);
    // The accepted UNORDERED path keeps its own describe entry; only an explicit ORDERED request uses the
    // ORDERED-capable variant, so a caller of the accepted slice observes exactly the same describe contract.
    MultiTargetDescriber.MultiTargetDescribeOutcome outcome =
        request.mode() == MultiTargetContract.ReadMode.ORDERED
            ? describer.describeForRead(request, plan, shared, true)
            : describer.describeForRead(request, plan, shared);
    ReadAttempt attempt = new ReadAttempt(outcome.fieldsCalls(), outcome.evidence());
    attempt.uniqueness = outcome.uniquenessCalls();
    if (outcome.failed())
      throw terminal(plan, outcome.failure(), attempt, null);
    MultiTargetReadBudget budget = new MultiTargetReadBudget(shared, plan.query().limit());
    MultiTargetDependencyGuard dependencies = new MultiTargetDependencyGuard(plan, catalog, routing, results,
        connections, datasetAuthorization, authorization);
    try {
      return executeRead(plan, request, outcome, attempt, budget, dependencies);
    } catch (MultiTargetRejection rejection) {
      // Every execution exit is adjudicated once, after all resources are closed: cancellation outranks a crossed
      // deadline, which outranks the budget, which outranks a rebind/revocation, which outranks an ordinary failure.
      // This failure terminal write is the last statement of this catch and sits in no other catch, and the success
      // terminal write of finish is equally outside every normalization boundary (R4, H05-READ-AUDIT-02): a runtime
      // failure of either terminal audit write propagates as its own exception instead of a second terminal record.
      throw terminal(plan, normalize(budget, plan, rejection), attempt, budget);
    }
  }

  /**
   * H05-MULTI-TARGET-READ-CONTINUATION (R1): the continuable open. The plan, the describe reuse, the shared
   * deadline and the frozen budgets are exactly the one-shot preview's; the difference is that a delivered page
   * does not end the plan: the executor keeps its slots (lease and cursor per route) across the page boundary and
   * the session repository freezes everything the plan already decided. Page 1 therefore returns either
   * {@code PREVIEW_FINISHED} (every remaining source really drained, one restricted terminal) or
   * {@code PREVIEW_PAGE} with a token/page continuation pointer and a live session. The one-shot entry
   * {@link #preview} keeps its {@code continuationSupported=false} semantics unchanged.
   *
   * <p>Failures before the first row phase (decisions, dedup state, session freeze) are adjudicated and
   * terminalized here exactly like a one-shot failure. Failures inside the executor are terminalized once by the
   * executor itself - session, resources and terminal record - and leave this method as themselves, never with a
   * second terminal.</p>
   */
  public MultiTargetReadResult open(MultiTargetReadRequest request, Duration window, AtomicBoolean cancelled) {
    requireMode(request);
    Plan plan = planner.plan(request);
    MultiTargetDescribeBudget shared = describer.budget(plan, window, RAW_BYTE_POOL, cancelled);
    MultiTargetDescriber.MultiTargetDescribeOutcome outcome =
        request.mode() == MultiTargetContract.ReadMode.ORDERED
            ? describer.describeForRead(request, plan, shared, true)
            : describer.describeForRead(request, plan, shared);
    ReadAttempt attempt = new ReadAttempt(outcome.fieldsCalls(), outcome.evidence());
    attempt.uniqueness = outcome.uniquenessCalls();
    if (outcome.failed())
      throw terminal(plan, outcome.failure(), attempt, null);
    MultiTargetReadBudget budget = new MultiTargetReadBudget(shared, plan.query().limit());
    MultiTargetDependencyGuard dependencies = new MultiTargetDependencyGuard(plan, catalog, routing, results,
        connections, datasetAuthorization, authorization);
    MultiTargetPreviewSessions.Entry entry;
    try {
      Map<String, FieldPolicyService.Decision> decisions = decisions(plan);
      MultiTargetDedupKeys.State dedup = MultiTargetDedupKeys.of(plan, outcome.fieldSets(), outcome.evidence());
      MultiTargetPageExecutor.SessionRead read =
          executor.newRead(plan, outcome.fieldSets(), outcome.evidence(), budget, dependencies);
      entry = sessions.create(plan, request, outcome.evidence(), outcome.fieldSets(), decisions, budget,
          dependencies, dedup, outcome.fieldsCalls(), outcome.uniquenessCalls(), outcome.logicalOutput(plan), read);
    } catch (MultiTargetRejection rejection) {
      throw terminal(plan, normalize(budget, plan, rejection), attempt, budget);
    } catch (RuntimeException failure) {
      throw terminal(plan, adjudicate(budget, plan, MultiTargetRejection.NO_TARGET_ORDINAL, Code.SOURCE_FAILED,
          failure), attempt, budget);
    }
    return executor.openPage(entry);
  }

  /**
   * H05-MULTI-TARGET-READ-CONTINUATION (R1): the one next page of a live plan. The shape gate (token and page
   * present) is the existing 400 request code; everything else is the session repository's stable refusal: an
   * unknown, ended or expired pointer, a replayed or skipped page or a concurrent page read is the 409
   * {@code MULTI_TARGET_CONTINUATION_INVALID} with zero lease and zero row query, and a caller that is not the
   * opener pair is the existing 403. Under the entry CAS the executor runs exactly the requested page of the
   * frozen plan.
   *
   * <p>H05-CONTINUATION-DATASET-PATH-01: {@code pathDatasetId} is the dataset id of the HTTP path the request
   * arrived on, so the continuation pointer is answered only on the dataset it was frozen for - a token presented
   * on a foreign dataset path is refused with the same stable 409 before any lease or row query, without
   * re-planning or re-describing anything.</p>
   */
  public MultiTargetReadResult nextPage(long pathDatasetId, String token, Integer page) {
    if (token == null || token.isBlank() || page == null)
      throw MultiTargetRejection.of(Code.REQUEST_INVALID, "", 0, MultiTargetRejection.NO_TARGET_ORDINAL);
    MultiTargetPreviewSessions.Entry entry = sessions.resolve(token);
    sessions.checkOwner(entry);
    if (pathDatasetId != entry.datasetId) {
      throw MultiTargetRejection.of(Code.CONTINUATION_INVALID, entry.planId, entry.targetCount,
          MultiTargetRejection.NO_TARGET_ORDINAL);
    }
    if (!sessions.beginRead(entry)) {
      throw MultiTargetRejection.of(Code.CONTINUATION_INVALID, entry.planId, entry.targetCount,
          MultiTargetRejection.NO_TARGET_ORDINAL);
    }
    try {
      sessions.requireNextPage(entry, page);
      return executor.readPage(entry, page);
    } finally {
      sessions.endRead(entry);
    }
  }

  /**
   * Entry shape of the read-execution slice: only {@code UNORDERED} and, since H05-MULTI-TARGET-READ-ORDERED R1,
   * an explicitly registered {@code ORDERED} request are read; since H05-MULTI-TARGET-READ-DEDUP R1 that ORDERED
   * request may also carry {@code DedupMode.EXPLICIT_KEY}. Every other non-NONE combination - above all UNORDERED +
   * EXPLICIT_KEY - is refused here as a request shape violation before any plan, lease or row query, so a keyed
   * request is never silently read as unordered or undeduplicated.
   */
  private static void requireMode(MultiTargetReadRequest request) {
    if (request == null || request.mode() == null) throw requestInvalid(request);
    if (request.dedup() != MultiTargetContract.DedupMode.NONE
        && request.mode() != MultiTargetContract.ReadMode.ORDERED)
      throw requestInvalid(request);
  }

  private static MultiTargetRejection requestInvalid(MultiTargetReadRequest request) {
    int targetCount = request == null ? 0 : request.targetCount();
    return MultiTargetRejection.of(Code.REQUEST_INVALID, "", targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
  }

  /**
   * The execution phase after a successful describe: one field-policy evaluation for the plan, then the serial
   * per-target reads, the final all-dependency review and the restricted-success terminal.
   *
   * <p>H05-READ-GUARD-01 (R3): the collaborators of this phase - the field-policy store behind {@link
   * #decisions(Plan)}, the target reads and the final dependency review - can fail with an ordinary runtime
   * exception that is not a domain rejection. Such a failure must still end the plan: it is normalized to {@link
   * Code#SOURCE_FAILED} for this execution phase, keeping the original cause and the facts that really happened, and
   * is then adjudicated by the very same priority rule as a domain rejection. Only the execution collaborators are
   * covered here.</p>
   *
   * <p>H05-READ-AUDIT-02 (R4): the catch above ends before the success terminal. {@link #finish} - the success
   * terminal audit write and the result build - runs after that boundary, so a {@code RuntimeException} of the audit
   * store itself propagates out of this method as itself instead of being normalized to {@code SOURCE_FAILED} and
   * instead of triggering a second, failed terminal record in {@link #preview}. The plan then ends with no
   * successfully recorded terminal; that miss is not retried or rewritten here.</p>
   */
  private MultiTargetReadResult executeRead(Plan plan, MultiTargetReadRequest request,
      MultiTargetDescriber.MultiTargetDescribeOutcome outcome, ReadAttempt attempt, MultiTargetReadBudget budget,
      MultiTargetDependencyGuard dependencies) {
    try {
      Map<String, FieldPolicyService.Decision> decisions = decisions(plan);
      if (MultiTargetFieldSets.ordered(plan)) {
        ordered(plan, outcome, decisions, attempt, budget, dependencies);
      } else {
        for (TargetPlan target : plan.targets()) {
          readTarget(plan, target, outcome.evidence().get(target.ordinal()), attempt, budget, decisions,
              dependencies);
          guard(budget, plan, target.ordinal());
          // A proven extra row ends the batch: the remaining targets never entered the row phase and stay NOT_RUN.
          if (attempt.hasMore) break;
        }
        dependencies.verifyAll();
        attempt.fillNotRun(plan, outcome.evidence());
        guard(budget, plan, plan.targetCount() - 1);
      }
    } catch (MultiTargetRejection rejection) {
      throw rejection;
    } catch (RuntimeException failure) {
      throw adjudicate(budget, plan, attempt.failedOrdinal(), Code.SOURCE_FAILED, failure);
    }
    // Both execution branches end here, past the normalization boundary (H05-READ-AUDIT-02): a RuntimeException
    // of the success terminal's audit store leaves this method as itself, never normalized and never answered by
    // a second terminal in preview.
    return finish(plan, request, outcome, attempt, budget);
  }

  /**
   * The ORDERED phase (H05-MULTI-TARGET-READ-ORDERED R1): the whole plan is read by one bounded k-way merge under
   * the shared deadline, cancellation, byte budgets and dependency review, with at most one lease and one cursor per
   * target and one buffered head per route. Every taken cursor and lease is already closed when the merge returns or
   * throws. The final all-dependency review of the plan runs after the merge whatever its answer - a merge that
   * drained the whole window and a merge that stopped on a proven extra row are both gated before the batch is
   * handed out (H05-READ-DEPENDENCY-01, design r6 §1.5).
   */
  private void ordered(Plan plan, MultiTargetDescriber.MultiTargetDescribeOutcome outcome,
      Map<String, FieldPolicyService.Decision> decisions, ReadAttempt attempt, MultiTargetReadBudget budget,
      MultiTargetDependencyGuard dependencies) {
    boolean more;
    // The plan-level dedup state of this execution (null for dedup=NONE): one shared instance feeds the commit
    // path below and the merge's probe, and is never reset per target, route, probe or output page.
    MultiTargetDedupKeys.State dedup = MultiTargetDedupKeys.of(plan, outcome.fieldSets(), outcome.evidence());
    try {
      MultiTargetOrderedMerge merge = new MultiTargetOrderedMerge(plan, outcome.fieldSets(), outcome.evidence(),
          connections, budget, dependencies, dedup);
      more = merge.run(commit(plan, outcome, decisions, attempt, budget, dedup, dependencies), attempt);
      attempt.dedup(dedup);
    } catch (MultiTargetRejection rejection) {
      throw rejection;
    } catch (RuntimeException failure) {
      throw adjudicate(budget, plan, MultiTargetRejection.NO_TARGET_ORDINAL, Code.SOURCE_FAILED, failure);
    } catch (Exception failure) {
      // A checked connector failure of the merge is the same plan-level source failure as an unchecked one; the
      // merge has already closed every cursor and lease it took before it raised it.
      throw adjudicate(budget, plan, MultiTargetRejection.NO_TARGET_ORDINAL, Code.SOURCE_FAILED, failure);
    }
    attempt.hasMore = more;
    if (more) attempt.fillNotRun(plan, outcome.evidence());
    // H05-READ-DEPENDENCY-01 (design r6 §1.5): a proven extra row never exempts the final all-plan dependency
    // review - closed, drained and never-opened targets included - before the batch may be handed out.
    dependencies.verifyAll();
    guard(budget, plan, plan.targetCount() - 1);
  }

  /**
   * The delivery pipeline of one merged row: the same field policy, masking and {@code __gm_target} boundary as the
   * serial path, the same {@code outputBytes} domain and the same plan-level output window. A refused commit is
   * answered - never thrown - so the merge can run exactly one real probe and answer {@code hasMore} truthfully. A
   * dependency verdict after the row's own mapping is a whole-batch failure, never a silently delivered row
   * (H05-READ-DEPENDENCY-01): it is thrown so the merge closes every taken resource and the plan exits once.
   */
  private MultiTargetOrderedMerge.Pipeline commit(Plan plan,
      MultiTargetDescriber.MultiTargetDescribeOutcome outcome, Map<String, FieldPolicyService.Decision> decisions,
      ReadAttempt attempt, MultiTargetReadBudget budget, MultiTargetDedupKeys.State dedup,
      MultiTargetDependencyGuard dependencies) {
    return (target, raw) -> {
      if (budget.outputFull()) return false;
      // A repeated dedup key drops the whole row raw-only: the fetch already charged rawRows/rawBytes, the output
      // window stays untouched, and the merge frees the head and keeps looking for the next committable row.
      if (dedup != null && !dedup.firstSeen(target.ordinal(), raw, false)) return true;
      Map<String, Object> logical = translate(plan, target, raw, decisions, outcome.evidence().get(target.ordinal()),
          policies);
      // H05-READ-DEPENDENCY-01 (design r6 §1.5): the row's own source target is reviewed right after its mapping
      // and masking - the mask call above is the first real collaborator of this row - and before it may be charged
      // or delivered. Buffered heads flow through this same pipeline, so a cached head is reviewed like a fresh row.
      dependencies.verify(target);
      int outputBytes = MultiTargetReadSupport.bytes(logical, plan, target.ordinal());
      if (budget.exceedsOutput(outputBytes)) throw adjudicate(budget, plan, target.ordinal(), Code.BUDGET, null);
      budget.chargeOutputRow(outputBytes);
      attempt.rows.add(logical);
      return true;
    };
  }

  /**
   * The one terminal rejection of an exit that is already a domain rejection. It goes through the very same
   * adjudication as every other exit, so a cancellation or a crossed deadline that became observable while the last
   * resources were closed still outranks it, while {@code adjudicate}'s own rule never downgrades a code the
   * rejection already carries. The attribution stays the rejection's own: a target exit already resolved it to that
   * target, and a plan-level boundary keeps its {@link MultiTargetRejection#NO_TARGET_ORDINAL}.
   */
  private static MultiTargetRejection normalize(MultiTargetReadBudget budget, Plan plan,
      MultiTargetRejection rejection) {
    return adjudicate(budget, plan, rejection.failedOrdinal(), rejection.reason(), rejection);
  }

  /** The frozen binding mapping already resolved by the planner; this slice never re-resolves to pick a target. */
  private static String physicalOf(TargetPlan target, String logical) {
    if (target.binding() == null || target.binding().mapping() == null) return null;
    for (FieldMapping mapping : target.binding().mapping())
      if (logical.equals(mapping.logical())) return mapping.physical();
    return null;
  }

  /**
   * One target's bounded read: dependency review, lease, open the verified cursor once, stream, close every taken
   * resource, and only then resolve the single failure code of this target. Nothing is adjudicated while a cursor or
   * a lease is still open, so a cancellation or deadline that becomes observable during the closing is never lost and
   * a plain source failure is never rewritten.
   */
  private void readTarget(Plan plan, TargetPlan target, TargetEvidence evidence, ReadAttempt attempt,
      MultiTargetReadBudget budget, Map<String, FieldPolicyService.Decision> decisions,
      MultiTargetDependencyGuard dependencies) {
    int ordinal = target.ordinal();
    TargetRead read = new TargetRead(ordinal, evidence.fieldsCalls());
    attempt.targets.add(read);
    Code candidate = null;
    Throwable cause = null;
    int attribution = ordinal;
    try {
      dependencies.verify(target);
      budget.check();
      attempt.leaseAttempts++;
      try (ConnectorSessions.Lease lease = connections.lease(target.dependency().connectionId())) {
        budget.check();
        QueryCursor cursor = null;
        try {
          cursor = open(plan, target, evidence, lease, budget, attempt, read);
          readRows(plan, target, evidence, read, attempt, budget, decisions, dependencies, cursor);
        } catch (VerifiedCursorException typed) {
          recordDispatchFact(typed.rowQueryDispatched(), attempt, read);
          candidate = typed.reason() == VerifiedCursorException.Reason.SCHEMA_DRIFT
              ? Code.SCHEMA_DRIFT : Code.SOURCE_FAILED;
          cause = typed;
        } catch (MultiTargetRejection rejection) {
          recordDispatchFact(MultiTargetReadSupport.wasDispatched(rejection), attempt, read);
          candidate = rejection.reason();
          cause = rejection;
          attribution = attribution(rejection, ordinal);
        } catch (RuntimeException failure) {
          candidate = Code.SOURCE_FAILED;
          cause = failure;
        } catch (Exception failure) {
          // The verified cursor and the row phase may still raise a checked connector failure of their own.
          candidate = Code.SOURCE_FAILED;
          cause = failure;
        } finally {
          Exception closeFailure = close(cursor);
          if (closeFailure != null && candidate == null) {
            candidate = Code.SOURCE_FAILED;
            cause = closeFailure;
          }
        }
      }
    } catch (MultiTargetRejection rejection) {
      candidate = rejection.reason();
      cause = rejection;
      attribution = attribution(rejection, ordinal);
    } catch (RuntimeException failure) {
      // E7b: a lease or other infrastructure failure before any dispatch is still a source failure of this target.
      candidate = Code.SOURCE_FAILED;
      cause = failure;
    }
    if (candidate == null) return;
    MultiTargetRejection rejection = adjudicate(budget, plan, attribution, candidate, cause);
    read.failed(rejection.reason());
    throw rejection;
  }

  /**
   * A plan-level boundary keeps its plan-level attribution: the shared budget raises cancellation and deadline
   * without a target, and that fact is not rewritten into the current target just because the boundary ran there.
   */
  private static int attribution(MultiTargetRejection rejection, int ordinal) {
    return rejection.failedOrdinal() == MultiTargetRejection.NO_TARGET_ORDINAL
        ? MultiTargetRejection.NO_TARGET_ORDINAL : ordinal;
  }

  /** Opens the one verified row query of this target and records the dispatch fact only when it really happened. */
  private QueryCursor open(Plan plan, TargetPlan target, TargetEvidence evidence, ConnectorSessions.Lease lease,
      MultiTargetReadBudget budget, ReadAttempt attempt, TargetRead read) throws Exception {
    ReadRequest physical = physicalRequest(plan, target, evidence);
    List<Field> compile = MultiTargetReadSupport.fields(evidence, false);
    List<Field> expected = MultiTargetReadSupport.fields(evidence, true);
    QueryCursor cursor = lease.session().openVerifiedCursor(physical, compile, expected, budget::check);
    // A session that returns no cursor broke the verified-cursor contract; no dispatch fact can be proven here.
    if (cursor == null) throw new IllegalStateException("verified cursor session returned no cursor");
    recordDispatchFact(true, attempt, read);
    return cursor;
  }

  /**
   * Streams one target under the plan-level output limit. A target that finds the output already full may only prove
   * or exclude further rows and commits nothing; a target that still has output room reads until the plan-level limit
   * is reached or its own cursor is really drained, and a full window is then followed by exactly one probe row. The
   * probe row is charged raw, never becomes output and is finally discarded with its cursor: no continuation exists.
   */
  private void readRows(Plan plan, TargetPlan target, TargetEvidence evidence, TargetRead read, ReadAttempt attempt,
      MultiTargetReadBudget budget, Map<String, FieldPolicyService.Decision> decisions,
      MultiTargetDependencyGuard dependencies, QueryCursor cursor) throws Exception {
    while (!budget.outputFull()) {
      budget.check();
      Map<String, Object> raw = fetch(plan, target, budget, dependencies, cursor);
      if (raw == null) return;
      Map<String, Object> logical = translate(plan, target, raw, decisions, evidence, policies);
      int outputBytes = MultiTargetReadSupport.bytes(logical, plan, target.ordinal());
      if (budget.exceedsOutput(outputBytes))
        throw adjudicate(budget, plan, target.ordinal(), Code.BUDGET, null);
      budget.chargeOutputRow(outputBytes);
      attempt.rows.add(logical);
      read.rows++;
    }
    probe(plan, target, read, attempt, budget, dependencies, cursor);
  }

  /**
   * One raw row fetch: the plan-level scan allowance, the row itself, the immediate scan fact and the shared raw byte
   * pool. The row is counted as scanned before its bytes are computed, and the source is reviewed again after the
   * remote read returned and before this row may be mapped into the output.
   */
  private Map<String, Object> fetch(Plan plan, TargetPlan target, MultiTargetReadBudget budget,
      MultiTargetDependencyGuard dependencies, QueryCursor cursor) throws Exception {
    if (!budget.canScanAnotherRow())
      throw adjudicate(budget, plan, target.ordinal(), Code.BUDGET, null);
    Map<String, Object> raw = cursor.next();
    if (raw == null) return null;
    budget.chargeRawRow();
    int rawBytes = MultiTargetReadSupport.bytes(raw, plan, target.ordinal());
    if (budget.exceedsRawBytes(rawBytes))
      throw adjudicate(budget, plan, target.ordinal(), Code.BUDGET, null);
    budget.chargeRawBytes(rawBytes);
    dependencies.verify(target);
    return raw;
  }

  /**
   * The single probe of a full window: one real row proves that more rows exist, then reading stops for good. The row
   * itself is deliberately dropped with the cursor, so this endpoint promises no next page and reports {@code
   * hasMore=false} only when every remaining target was really opened and excluded.
   */
  private void probe(Plan plan, TargetPlan target, TargetRead read, ReadAttempt attempt, MultiTargetReadBudget budget,
      MultiTargetDependencyGuard dependencies, QueryCursor cursor) throws Exception {
    budget.check();
    if (fetch(plan, target, budget, dependencies, cursor) == null) return;
    read.hasMore = true;
    attempt.hasMore = true;
  }

  /**
   * The existing output boundary: the same {@link FieldPolicyService} VIEW decisions and the same masking the
   * single-target mapper applies, evaluated once per plan because every target reads the same dataset fields.
   */
  private Map<String, FieldPolicyService.Decision> decisions(Plan plan) {
    String resource = access.resource(plan.datasetId());
    Map<String, FieldPolicyService.Decision> decisions = new LinkedHashMap<>();
    for (String logical : plan.query().fields())
      decisions.put(logical, policies.decide(resource, logical, FieldPolicyService.Action.VIEW));
    return decisions;
  }

  /**
   * One logical output row: each requested field keeps the normalized value of its frozen physical column, a
   * masked field is masked exactly like the single-target path, a field the policy denies never appears, and the
   * fixed {@code __gm_target} ordinal column is appended.
   */
  /** Shared with {@link MultiTargetPageExecutor}: the one logical output row of one physical row. */
  static Map<String, Object> translate(Plan plan, TargetPlan target, Map<String, Object> raw,
      Map<String, FieldPolicyService.Decision> decisions, TargetEvidence evidence, FieldPolicyService policies) {
    Map<String, Object> row = new LinkedHashMap<>();
    for (String logical : plan.query().fields()) {
      FieldPolicyService.Decision decision = decisions.get(logical);
      if (decision == null || !decision.allowed()) continue;
      String physical = MultiTargetReadSupport.physicalOf(target, logical);
      if (physical == null || !evidence.expectedResultFields().contains(physical)) continue;
      Object value = raw.get(physical);
      if (decision.masked() && value != null) value = policies.mask(value.toString(), decision.maskPattern());
      row.put(logical, value);
    }
    row.put(MultiTargetFieldSets.TARGET_COLUMN, target.ordinal());
    return row;
  }

  /** Shared with {@link MultiTargetPageExecutor}: the physical row query of one target. */
  static ReadRequest physicalRequest(Plan plan, TargetPlan target, TargetEvidence evidence) {
    List<String> expected = evidence.expectedResultFields();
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
    return new ReadRequest(target.namespace(), target.object(), expected, filters, sort, plan.query().limit(),
        null, null, null, null);
  }

  /** Closes the cursor exactly once; a close failure is returned, never swallowed, and never blocks the lease. */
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
   * One target's dispatch fact, counted exactly once and only when the row query really reached the source: either the
   * open returned, or a verified-cursor failure carried the fact on the connector layer's own suppressed channel. A
   * failure with no such marker counts as not dispatched instead of being assumed, and a success is never counted
   * twice because the row phase re-checks nothing.
   */
  private static void recordDispatchFact(boolean dispatched, ReadAttempt attempt, TargetRead read) {
    if (!dispatched) return;
    attempt.dispatches++;
    attempt.rowQueries++;
    read.rowQueries = 1;
  }

  /**
   * One terminal code per overlapped fact (design 闁?): caller cancellation, then a crossed shared deadline, then
   * the byte budget, then the field/authorisation/version policy codes, then the ordinary failure. A fact the
   * candidate already is never downgrades.
   */
  /** Shared with {@link MultiTargetPageExecutor}: one adjudication of an execution failure, priority-ranked. */
  static MultiTargetRejection adjudicate(MultiTargetReadBudget budget, Plan plan, int ordinal,
      Code candidate, Throwable cause) {
    Code code = candidate;
    if (budget.cancelled() && rank(code) < rank(Code.CANCELLED)) code = Code.CANCELLED;
    else if (budget.deadlineCrossed() && rank(code) < rank(Code.TIMEOUT)) code = Code.TIMEOUT;
    MultiTargetRejection rejection = MultiTargetRejection.of(code, plan.planId(), plan.targetCount(), ordinal);
    if (cause != null) rejection.initCause(cause);
    return rejection;
  }

  private static int rank(Code code) {
    return switch (code) {
      case CANCELLED -> 6;
      case TIMEOUT -> 5;
      case BUDGET -> 4;
      case REBINDED, REVOKED -> 3;
      default -> 0;
    };
  }

  /** A crossing keeps its own target attribution, exactly like the describe guard. */
  private static void guard(MultiTargetReadBudget budget, Plan plan, int ordinal) {
    try {
      budget.check();
    } catch (MultiTargetRejection rejection) {
      throw MultiTargetRejection.of(rejection.reason(), plan.planId(), plan.targetCount(), ordinal);
    }
  }

  /**
   * The single plan-level terminal record. The call counters are the real cumulative facts: a rejection after a
   * successful describe keeps the fields calls that really happened, the ORDERED uniqueness evidence queries that
   * were really issued are never rewritten to zero, and lease, dispatch and row query facts are never rewritten to
   * zero because a later target failed.
   */
  private MultiTargetRejection terminal(Plan plan, MultiTargetRejection rejection, ReadAttempt attempt,
      MultiTargetReadBudget budget) {
    Code reason = rejection.reason();
    String action = reason == Code.CANCELLED ? MultiTargetAudit.ACTION_CANCELLED
        : reason == Code.CONTRACT_MISMATCH ? MultiTargetAudit.ACTION_REJECTED : MultiTargetAudit.ACTION_FAILED;
    int scanned = budget == null ? 0 : budget.rawRows();
    if (attempt.uniqueness == 0)
      audit.terminal(action, plan.planId(), plan.datasetId(), plan.targetCount(), rejection.failedOrdinal(),
          reason.code(), attempt.fieldsCalls, attempt.leaseAttempts, attempt.dispatches, attempt.rowQueries, scanned);
    else
      audit.terminal(action, plan.planId(), plan.datasetId(), plan.targetCount(), rejection.failedOrdinal(),
          reason.code(), attempt.fieldsCalls, attempt.uniqueness, attempt.leaseAttempts, attempt.dispatches,
          attempt.rowQueries, scanned);
    return rejection;
  }

  /**
   * The restricted preview batch. Its terminal action is {@code MULTI_TARGET_PREVIEW_FINISHED} with the explicit
   * {@code BOUNDED_PREVIEW} code: it means this bounded preview ended, not that every source was exhausted, so it is
   * never the completion action R6 E14 reserves for a proven complete read and the response stays non-exportable and
   * without continuation.
   */
  private MultiTargetReadResult finish(Plan plan, MultiTargetReadRequest request,
      MultiTargetDescriber.MultiTargetDescribeOutcome outcome, ReadAttempt attempt, MultiTargetReadBudget budget) {
    if (attempt.uniqueness == 0)
      audit.terminal(MultiTargetAudit.ACTION_PREVIEW_FINISHED, plan.planId(), plan.datasetId(), plan.targetCount(),
          MultiTargetRejection.NO_TARGET_ORDINAL, MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW,
          attempt.fieldsCalls, attempt.leaseAttempts, attempt.dispatches, attempt.rowQueries, budget.rawRows());
    else
      audit.terminal(MultiTargetAudit.ACTION_PREVIEW_FINISHED, plan.planId(), plan.datasetId(), plan.targetCount(),
          MultiTargetRejection.NO_TARGET_ORDINAL, MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW,
          attempt.fieldsCalls, attempt.uniqueness, attempt.leaseAttempts, attempt.dispatches, attempt.rowQueries,
          budget.rawRows());
    return new MultiTargetReadResult(plan.planId(), request.mode(), request.dedup(),
        MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED, attempt.fieldsCalls, attempt.uniqueness,
        attempt.leaseAttempts, attempt.dispatches, attempt.rowQueries, budget.rawRows(), budget.usedRawBytes(),
        budget.outputRows(), budget.outputBytes(), outcome.logicalOutput(plan), attempt.rows, attempt.hasMore,
        MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW, false, false, attempt.summaries(),
        plan.query().dedupKeys(), attempt.seenKeys, attempt.seenKeyBytes, attempt.dedupDropped,
        attempt.dedupProbeDropped);
  }

  /**
   * Read-phase attempt state: cumulative plan facts plus the per-target summaries of the batch. It is also the fact
   * channel of the ORDERED merge ({@link MultiTargetOrderedMerge.SlotFacts}): a lease attempt and a dispatch are
   * counted exactly where they really happened, and a target the merge opened reports its own row query fact.
   */
  private static final class ReadAttempt implements MultiTargetOrderedMerge.SlotFacts {
    private final int fieldsCalls;
    private final List<TargetEvidence> evidence;
    private final List<Map<String, Object>> rows = new ArrayList<>();
    private final List<TargetRead> targets = new ArrayList<>();
    private int uniqueness;
    private int leaseAttempts;
    private int dispatches;
    private int rowQueries;
    private boolean hasMore;
    private long seenKeys;
    private long seenKeyBytes;
    private long dedupDropped;
    private long dedupProbeDropped;

    ReadAttempt(int fieldsCalls, List<TargetEvidence> evidence) {
      this.fieldsCalls = fieldsCalls;
      this.evidence = List.copyOf(evidence);
    }

    /** Copies the dedup facts of a finished EXPLICIT_KEY merge; a NONE execution ({@code null}) stays zeroed. */
    private void dedup(MultiTargetDedupKeys.State dedup) {
      if (dedup == null) return;
      seenKeys = dedup.seenKeys();
      seenKeyBytes = dedup.seenKeyBytes();
      dedupDropped = dedup.dropped();
      dedupProbeDropped = dedup.probeDropped();
    }

    /** E7b fact: the lease really reached the external resource, whether or not the open succeeded afterwards. */
    @Override public void leased(int ordinal) {
      leaseAttempts++;
      targets.add(new TargetRead(ordinal, fieldsCalls(ordinal)));
    }

    /** The verified cursor really returned, so the row query really reached the source exactly once. */
    @Override public void dispatched(int ordinal, QueryCursor cursor) {
      dispatches++;
      rowQueries++;
      TargetRead read = target(ordinal);
      if (read != null) read.rowQueries = 1;
    }

    /** The frozen describe evidence of one target; the merge always opens targets of this same plan. */
    private int fieldsCalls(int ordinal) {
      return ordinal >= 0 && ordinal < evidence.size() ? evidence.get(ordinal).fieldsCalls() : 0;
    }

    private TargetRead target(int ordinal) {
      for (TargetRead read : targets) if (read.ordinal == ordinal) return read;
      return null;
    }

    /**
     * The target this execution phase really reached, for the failure exits that have no domain rejection of their
     * own: the ordinal of the last target that entered the row phase, or {@link MultiTargetRejection#NO_TARGET_ORDINAL}
     * when no target was entered at all - a plan-level boundary such as the field-policy evaluation is never
     * attributed to a target that never ran. A failure inside a target keeps that target's own ordinal, which the
     * target's own exit already carries.
     */
    private int failedOrdinal() {
      return targets.isEmpty() ? MultiTargetRejection.NO_TARGET_ORDINAL : targets.get(targets.size() - 1).ordinal;
    }

    /**
     * Targets that never entered the row phase keep their real describe fields count and report zero row queries.
     * The plan-level output limit may legitimately stop the batch before a later target is opened, and this endpoint
     * never infers a {@code hasMore=false} answer from such a target: it is reported as {@code NOT_RUN} instead.
     */
    private void fillNotRun(Plan plan, List<TargetEvidence> evidence) {
      for (int ordinal = targets.size(); ordinal < plan.targetCount(); ordinal++)
        targets.add(TargetRead.notRun(ordinal, evidence.get(ordinal).fieldsCalls()));
    }

    private List<TargetReadSummary> summaries() {
      List<TargetReadSummary> summaries = new ArrayList<>();
      for (TargetRead target : targets)
        summaries.add(new TargetReadSummary(target.ordinal, target.state, target.fieldsCalls, target.rowQueries,
            target.rows, target.hasMore));
      return List.copyOf(summaries);
    }
  }

  /** One target inside the batch: its own call facts, committed rows and the real probe answer. */
  private static final class TargetRead {
    private final int ordinal;
    private final int fieldsCalls;
    private TargetReadState state = TargetReadState.READ;
    private int rowQueries;
    private int rows;
    private boolean hasMore;

    TargetRead(int ordinal, int fieldsCalls) { this.ordinal = ordinal; this.fieldsCalls = fieldsCalls; }

    private static TargetRead notRun(int ordinal, int fieldsCalls) {
      TargetRead read = new TargetRead(ordinal, fieldsCalls);
      read.state = TargetReadState.NOT_RUN;
      return read;
    }

    /** A failure keeps the target's real facts; the state only records what really happened to it. */
    private void failed(Code reason) {
      if (state == TargetReadState.READ)
        state = reason == Code.CANCELLED ? TargetReadState.CANCELLED : TargetReadState.FAILED;
    }
  }
}
