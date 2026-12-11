package com.gmweb.routing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.UniqueKeyEvidence;
import com.gmweb.routing.MultiTargetContract.DedupMode;
import com.gmweb.routing.MultiTargetContract.MultiTargetReadRequest;
import com.gmweb.routing.MultiTargetContract.ReadMode;
import com.gmweb.routing.MultiTargetDescribeResult.ColumnEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.PlanState;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.TargetState;
import com.gmweb.routing.MultiTargetFieldSets.TargetFieldSets;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.MultiTargetRejection.Code;
import com.gmweb.routing.RoutingContract.FieldMapping;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

/**
 * Metadata preflight of an explicit multi-target plan (H05-MULTI-TARGET-DESCRIBE-IMPLEMENTATION).
 *
 * <p>The only planning source is {@link MultiTargetPlanner#plan}. This service accepts {@code UNORDERED} with
 * {@code dedup=NONE}; {@code ORDERED} and {@code EXPLICIT_KEY} are rejected with zero describe calls. Each accepted
 * target gets at most one {@code Session.fields} call on the connection the plan already resolved. No row cursor is
 * opened and {@code executeQuery} is never invoked. A direct {@code plan} call never enters this service.</p>
 *
 * <p>The describe evidence is stamped only with the connection version actually read from the live configuration the
 * lease uses, before the lease and again after {@code fields} returned; a drift is the stable rebind rejection.</p>
 */
@Service
public class MultiTargetDescriber {
  private final MultiTargetPlanner planner;
  private final DataConnectionService connections;
  private final MultiTargetAudit audit;
  private final ObjectMapper json;

  /** Single injection constructor: Spring component discovery must have exactly one candidate (H05-DESCRIBE-WIRING-01). */
  public MultiTargetDescriber(MultiTargetPlanner planner, DataConnectionService connections, MultiTargetAudit audit,
      ObjectMapper json) {
    this.planner = planner;
    this.connections = connections;
    this.audit = audit;
    this.json = json;
  }

  /**
   * Source of the {@code describedAt} stamp: the real clock in production. A package-private fixture may pin one
   * known moment so the byte-budget boundary test charges deterministic evidence (H05-DESCRIBE-BUDGET-TEST-01);
   * it is not a Spring injection point and the container keeps the real-time default.
   */
  private Supplier<Instant> describedAtSource = Instant::now;

  /** Test fixture only: pins the stamp source. No second constructor is added, so WIRING-01 stays closed. */
  void describeAt(Supplier<Instant> source) { describedAtSource = source; }

  /** Describes with the preview byte ceiling and a caller-owned cancellation flag. */
  public MultiTargetDescribeResult describe(MultiTargetReadRequest request, Duration window, AtomicBoolean cancelled) {
    return describe(request, window, MultiTargetDescribeBudget.PREVIEW_RAW_BYTES, cancelled);
  }

  /**
   * Plans first. Plan rejection is unchanged and performs zero describe calls. Metadata runs only after the plan is
   * accepted and the mode is unordered with no dedup. Fields calls that already happened are kept on failure. The
   * shared deadline is the smallest target connection timeout, never above the caller's window (design §1.3).
   *
   * <p>STARTED is written once, after the local contract work and immediately before the first external call, so a
   * describe that fails before any external call writes exactly one terminal REJECTED record without STARTED. Every
   * boundary check attributes a crossing to the target whose boundary it is: {@code NO_TARGET_ORDINAL} only before
   * the first target started, otherwise the current target.</p>
   */
  public MultiTargetDescribeResult describe(MultiTargetReadRequest request, Duration window, int byteLimit,
      AtomicBoolean cancelled) {
    Plan plan = planner.plan(request);
    MultiTargetDescribeOutcome outcome =
        describeForRead(request, plan, budget(plan, window, byteLimit, cancelled), false);
    if (outcome.failed())
      throw terminal(plan, outcome.failure(), outcome.fieldsCalls());
    return outcome.result();
  }

  /**
   * Shared describe core for the execution slice (H05-MULTI-TARGET-READ-EXECUTION): the caller plans exactly once
   * and owns the single terminal audit. This method writes STARTED at the same boundary (after the local contract
   * work, immediately before the first external call) and never writes a terminal record; on failure the outcome
   * carries the failure plus the per-target evidence with the real {@code fields} counts, so the caller can emit one
   * terminal audit with truthful facts. No behaviour of the public entry changes.
   *
   * <p>Accepted UNORDERED shape: no stable key and no uniqueness evidence query.</p>
   */
  MultiTargetDescribeOutcome describeForRead(MultiTargetReadRequest request, Plan plan,
      MultiTargetDescribeBudget budget) {
    return describeForRead(request, plan, budget, false);
  }

  /**
   * Shared describe core, ORDERED-capable variant (H05-MULTI-TARGET-READ-ORDERED R1): with {@code allowOrdered} the
   * row-read entry may describe an explicit {@code ORDERED} request whose stable key is registered. Each target then
   * also spends at most one bounded, read-only uniqueness evidence query inside the same describe budget and must
   * prove a non-null constraint whose physical column set exactly equals the stable key mapped through its own
   * binding; a missing or non-matching evidence rejects the whole plan before any row query. The standalone
   * {@code /describe} entry keeps {@code allowOrdered=false} and stays UNORDERED-only.
   */
  MultiTargetDescribeOutcome describeForRead(MultiTargetReadRequest request, Plan plan,
      MultiTargetDescribeBudget budget, boolean allowOrdered) {
    Attempt attempt = new Attempt();
    try {
      requireMode(request, plan, allowOrdered);
      List<TargetFieldSets> fieldSets = MultiTargetFieldSets.build(plan);
      audit.started(plan.planId(), plan.datasetId(), plan.targetCount());
      guard(budget, plan, MultiTargetRejection.NO_TARGET_ORDINAL);
      for (TargetPlan target : plan.targets()) {
        describeTarget(plan, target, fieldSets.get(target.ordinal()), budget, attempt, allowOrdered);
        guard(budget, plan, target.ordinal());
      }
      admit(plan, attempt.evidence);
      orderedTargets(plan, fieldSets, attempt, allowOrdered);
      guard(budget, plan, plan.targetCount() - 1);
      return new MultiTargetDescribeOutcome(finish(plan, request, attempt, budget.usedBytes(), fieldSets), null,
          List.copyOf(attempt.evidence), attempt.fieldsCalls, fieldSets, attempt.uniquenessCalls);
    } catch (MultiTargetRejection rejection) {
      markStarted(attempt.evidence, rejection.reason() == Code.CANCELLED ? TargetState.CANCELLED : TargetState.FAILED);
      fillNotRun(plan, attempt.evidence);
      return new MultiTargetDescribeOutcome(null, rejection, List.copyOf(attempt.evidence), attempt.fieldsCalls,
          List.of(), attempt.uniquenessCalls);
    }
  }

  /** Either the admitted describe result, or the failure with the evidence and call counts it really made. */
  record MultiTargetDescribeOutcome(MultiTargetDescribeResult result, MultiTargetRejection failure,
      List<TargetEvidence> evidence, int fieldsCalls, List<TargetFieldSets> fieldSets, int uniquenessCalls) {
    /** Accepted UNORDERED describe shape: three field sets are not handed over and no uniqueness query ran. */
    MultiTargetDescribeOutcome(MultiTargetDescribeResult result, MultiTargetRejection failure,
        List<TargetEvidence> evidence, int fieldsCalls) {
      this(result, failure, evidence, fieldsCalls, List.of(), 0);
    }

    boolean failed() { return failure != null; }

    /**
     * The caller-visible logical output of this describe: the admitted result when it exists, otherwise the same
     * request projection the field sets were built from. A successful describe always carries its result; the
     * fallback keeps the derived output identical instead of depending on a nullable record field.
     */
    List<String> logicalOutput(Plan plan) {
      if (result != null) return result.logicalOutput();
      return MultiTargetFieldSets.logicalOutput(plan.query().fields());
    }
  }

  /**
   * One shared deadline covers every target: the caller's window, never above the smallest connection
   * {@code timeoutSeconds} (design §1.3). Reading the settings is local configuration; a failure rejects the target
   * it was reading for before any external call. A window this slice cannot serve is a stable contract rejection.
   */
  MultiTargetDescribeBudget budget(Plan plan, Duration window, int byteLimit, AtomicBoolean cancelled) {
    long timeoutSeconds = Long.MAX_VALUE;
    for (TargetPlan target : plan.targets()) {
      try {
        timeoutSeconds = Math.min(timeoutSeconds, connections
            .settings(connections.require(target.dependency().connectionId())).timeoutSeconds());
      } catch (RuntimeException failure) {
        throw MultiTargetRejection.of(Code.CONTRACT_MISMATCH, plan.planId(), plan.targetCount(), target.ordinal());
      }
    }
    Duration ceiling = Duration.ofSeconds(timeoutSeconds);
    Duration shared = window.compareTo(ceiling) <= 0 ? window : ceiling;
    try {
      return new MultiTargetDescribeBudget(shared, byteLimit, cancelled);
    } catch (IllegalArgumentException invalid) {
      throw MultiTargetRejection.of(Code.CONTRACT_MISMATCH, plan.planId(), plan.targetCount(),
          MultiTargetRejection.NO_TARGET_ORDINAL);
    }
  }

  /**
   * The read-execution entry reads {@code UNORDERED} and - since H05-MULTI-TARGET-READ-ORDERED R1 and only when the
   * caller says so - an explicit {@code ORDERED} request with a registered stable key. Since
   * H05-MULTI-TARGET-READ-DEDUP R1 that ORDERED request may also carry {@code DedupMode.EXPLICIT_KEY}; an explicit
   * key on any other shape and a missing stable key are rejected before {@code fields()}, so an unordered or an
   * undeduplicated read is never silently served for a keyed request.
   */
  private static void requireMode(MultiTargetReadRequest request, Plan plan, boolean allowOrdered) {
    boolean ordered = request.mode() == ReadMode.ORDERED && allowOrdered;
    boolean dedupAdmitted = request.dedup() == DedupMode.NONE
        || (ordered && request.dedup() == DedupMode.EXPLICIT_KEY);
    if (request.mode() == null || !dedupAdmitted || (request.mode() == ReadMode.ORDERED && !ordered)
        || (ordered && (plan.query().stableKey() == null || plan.query().stableKey().isEmpty())))
      throw MultiTargetRejection.of(Code.CONTRACT_MISMATCH, plan.planId(), plan.targetCount(),
          MultiTargetRejection.NO_TARGET_ORDINAL);
  }

  /**
   * One target, one {@code fields} call. The version is verified before the lease and after the call, the budget is
   * checked before the lease, after the lease, and after the call, and the byte charge adjudicates its own overflow.
   * On any failure the current ordinal is explicit, the fields fact is kept and the lease, when acquired, is closed.
   * An ORDERED request spends at most one further, bounded uniqueness evidence call inside the same lease, budget and
   * deadline; that attempt is counted even when it fails, so a failed evidence query never looks like zero calls.
   */
  private void describeTarget(Plan plan, TargetPlan target, TargetFieldSets sets, MultiTargetDescribeBudget budget,
      Attempt attempt, boolean allowOrdered) {
    int ordinal = target.ordinal();
    int callsBefore = attempt.fieldsCalls;
    try {
      verifyConnectionVersion(plan, target);
      budget.check();
      try (ConnectorSessions.Lease lease = connections.lease(target.dependency().connectionId())) {
        budget.check();
        attempt.fieldsCalls++;
        List<Field> described = lease.session().fields(target.namespace(), target.object());
        budget.check();
        long verified = verifyConnectionVersion(plan, target);
        List<ColumnEvidence> columns = columns(plan, target, sets, described, verified);
        List<String> uniqueKeyColumns = List.of();
        if (allowOrdered && plan.mode() == ReadMode.ORDERED)
          uniqueKeyColumns = uniqueness(plan, target, sets, lease, budget, attempt);
        attempt.evidence.add(new TargetEvidence(ordinal, TargetState.DESCRIBED, 1, 0, columns,
            sets.compileFields(), sets.expectedResultFields(), uniqueKeyColumns));
        charge(budget, plan, ordinal, columns, uniqueKeyColumns);
      }
    } catch (MultiTargetRejection rejection) {
      recordStartedFailure(attempt, ordinal, callsBefore);
      Throwable cause = rejection.getCause() == null ? rejection : rejection.getCause();
      throw adjudicate(budget, plan, ordinal, rejection.reason(), cause);
    } catch (Exception failure) {
      recordStartedFailure(attempt, ordinal, callsBefore);
      throw adjudicate(budget, plan, ordinal, Code.CONTRACT_MISMATCH, failure);
    }
  }

  /**
   * The ORDERED uniqueness evidence of one target: at most one bounded read-only query inside the same describe
   * budget, deadline and lease, and an exact column-set admission of the answer. The attempt is counted even when the
   * call fails, and every failure of this stage - a connector without the capability, a missing object, a driver
   * failure or an answer that does not prove the key - is the stable {@code MULTI_TARGET_STABLE_KEY_NOT_UNIQUE}
   * refusal of this target (design §3.2/M34-M37/M50-M52), never a silently unordered read.
   */
  private List<String> uniqueness(Plan plan, TargetPlan target, TargetFieldSets sets, ConnectorSessions.Lease lease,
      MultiTargetDescribeBudget budget, Attempt attempt) {
    int ordinal = target.ordinal();
    try {
      budget.check();
      attempt.uniquenessCalls++;
      List<UniqueKeyEvidence> evidence = lease.session().uniqueKeys(target.namespace(), target.object());
      budget.check();
      verifyConnectionVersion(plan, target);
      return matchingKey(plan, target, sets, evidence);
    } catch (MultiTargetRejection rejection) {
      // The shared boundary facts keep their own code; every other refusal of this stage is the key's own refusal.
      if (rejection.reason() == Code.BUDGET || rejection.reason() == Code.TIMEOUT
          || rejection.reason() == Code.CANCELLED || rejection.reason() == Code.REBINDED)
        throw rejection;
      throw adjudicate(budget, plan, ordinal, Code.STABLE_KEY_NOT_UNIQUE, rejection);
    } catch (Exception failure) {
      throw adjudicate(budget, plan, ordinal, Code.STABLE_KEY_NOT_UNIQUE, failure);
    }
  }

  /**
   * The ORDERED uniqueness admission of every target (design §3.2 ORDER-01/M34-M37/M50-M52). A target is admitted
   * only when the evidence it returned holds a PRIMARY KEY or UNIQUE constraint whose complete physical column set
   * exactly equals the registered stable key's physical column set of that target and whose every member is NOT NULL.
   * A prefix, subset, superset, nullable member, missing evidence or a connector that cannot prove uniqueness is the
   * stable {@code MULTI_TARGET_STABLE_KEY_NOT_UNIQUE} rejection before any row query - the key is never guessed from
   * a primary key, never proven by reading data rows and never silently dropped in favour of an unordered read.
   */
  private void orderedTargets(Plan plan, List<TargetFieldSets> fieldSets, Attempt attempt, boolean allowOrdered) {
    if (!allowOrdered || plan.mode() != ReadMode.ORDERED) return;
    for (TargetPlan target : plan.targets()) {
      int ordinal = target.ordinal();
      TargetEvidence evidence = evidence(attempt, ordinal);
      if (evidence == null || evidence.state() != TargetState.DESCRIBED)
        throw stableKeyRejection(plan, ordinal);
      List<String> key = keyOf(fieldSets.get(ordinal));
      List<String> constraint = evidence.uniqueKeyColumns();
      if (key.isEmpty() || constraint.isEmpty() || !sameColumnSet(key, constraint))
        throw stableKeyRejection(plan, ordinal);
    }
  }

  /**
   * The unique constraint of one target that admits its stable key, or a stable rejection. Every member must be
   * NOT NULL; the column set is compared after de-duplication, so a composite constraint is admitted only when it is
   * exactly the stable key and never when it merely contains it.
   */
  private static List<String> matchingKey(Plan plan, TargetPlan target, TargetFieldSets sets,
      List<UniqueKeyEvidence> evidence) {
    int ordinal = target.ordinal();
    List<String> key = keyOf(sets);
    if (key.isEmpty() || evidence == null) throw stableKeyRejection(plan, ordinal);
    for (UniqueKeyEvidence candidate : evidence) {
      List<String> columns = nonNullColumns(candidate);
      if (columns.isEmpty()) continue;
      if (sameColumnSet(key, columns)) return columns;
    }
    throw stableKeyRejection(plan, ordinal);
  }

  /** The physical stable key columns of one target, de-duplicated in registration order. */
  private static List<String> keyOf(TargetFieldSets sets) {
    return sets == null ? List.of() : sets.stableKeyPhysical();
  }

  /** The constraint's physical columns when every member is NOT NULL; an empty list means it cannot prove a key. */
  private static List<String> nonNullColumns(UniqueKeyEvidence candidate) {
    if (candidate == null || candidate.kind() == null || candidate.orderedColumns().isEmpty()) return List.of();
    List<String> columns = new ArrayList<>();
    for (UniqueKeyEvidence.Column column : candidate.orderedColumns()) {
      if (column == null || column.name() == null || column.name().isBlank() || column.nullable()) return List.of();
      if (!columns.contains(column.name())) columns.add(column.name());
    }
    return List.copyOf(columns);
  }

  /** Exact set equality of two physical column sets, independent of registration order and of duplicates. */
  private static boolean sameColumnSet(List<String> left, List<String> right) {
    if (left == null || right == null) return false;
    return new LinkedHashSet<>(left).equals(new LinkedHashSet<>(right));
  }

  private static MultiTargetRejection stableKeyRejection(Plan plan, int ordinal) {
    return MultiTargetRejection.of(Code.STABLE_KEY_NOT_UNIQUE, plan.planId(), plan.targetCount(), ordinal);
  }

  private static TargetEvidence evidence(Attempt attempt, int ordinal) {
    for (TargetEvidence recorded : attempt.evidence) if (recorded.ordinal() == ordinal) return recorded;
    return null;
  }

  /**
   * Describe evidence may only carry a connection version it actually read. The lease is opened from the live
   * configuration, so the current version comes from the same source the lease uses; a drift is the stable rebind
   * rejection (design §1.2), whether it happened before the lease or while {@code fields} was in flight.
   */
  private long verifyConnectionVersion(Plan plan, TargetPlan target) {
    try {
      long current = connections.require(target.dependency().connectionId()).getConfigVersion();
      if (current != target.versions().connection())
        throw MultiTargetRejection.of(Code.REBINDED, plan.planId(), plan.targetCount(), target.ordinal());
      return current;
    } catch (MultiTargetRejection rejection) {
      throw rejection;
    } catch (RuntimeException failure) {
      MultiTargetRejection rejection =
          MultiTargetRejection.of(Code.REBINDED, plan.planId(), plan.targetCount(), target.ordinal());
      rejection.initCause(failure);
      throw rejection;
    }
  }

  /** Charges the locally built evidence bytes; an overflow is adjudicated so cancellation and deadline outrank it. */
  private void charge(MultiTargetDescribeBudget budget, Plan plan, int ordinal, List<ColumnEvidence> columns,
      List<String> uniqueKeyColumns) {
    String document = evidenceJson(columns, uniqueKeyColumns, plan, ordinal);
    int bytes = document.getBytes(StandardCharsets.UTF_8).length;
    if (budget.exceeds(bytes)) throw adjudicate(budget, plan, ordinal, Code.BUDGET, null);
    budget.charge(bytes);
  }

  /**
   * One terminal code per overlapped fact (design §2.1): caller cancellation, then a crossed shared deadline, then
   * the byte budget, then the rebind code, then the ordinary failure. {@code candidate} is the fact observed at the
   * failure site; a budget fact outranks it, and a fact the candidate already is never downgrades it.
   */
  private static MultiTargetRejection adjudicate(MultiTargetDescribeBudget budget, Plan plan, int ordinal,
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
      case CANCELLED -> 4;
      case TIMEOUT -> 3;
      case BUDGET -> 2;
      case REBINDED -> 1;
      default -> 0;
    };
  }

  /**
   * A target whose describe already started does not fall back to NOT_RUN: the failed attempt is recorded as FAILED
   * with the fields calls it actually made, and the budget charge moves before no other target. An entry that is
   * already recorded (the byte charge failed after a successful describe) is kept and re-marked by the caller.
   */
  private static void recordStartedFailure(Attempt attempt, int ordinal, int callsBefore) {
    for (TargetEvidence recorded : attempt.evidence)
      if (recorded.ordinal() == ordinal) return;
    attempt.evidence.add(new TargetEvidence(ordinal, TargetState.FAILED, attempt.fieldsCalls - callsBefore, 0,
        List.of(), List.of(), List.of()));
  }  private List<ColumnEvidence> columns(Plan plan, TargetPlan target, TargetFieldSets sets, List<Field> described,
      long connectionVersion) {
    Map<String, Field> byName = index(described, plan, target.ordinal());
    Instant describedAt = describedAtSource.get();
    List<ColumnEvidence> columns = new ArrayList<>();
    for (String physical : sets.compileFields()) {
      Field field = byName.get(physical);
      if (field == null || field.type() == null)
        throw MultiTargetRejection.of(Code.CONTRACT_MISMATCH, plan.planId(), plan.targetCount(), target.ordinal());
      boolean returned = sets.expectedResultFields().contains(physical);
      if (returned && !MultiTargetTypeAdmission.describable(
          new MultiTargetTypeAdmission.Evidence(field.type(), field.nativeType())))
        throw MultiTargetRejection.of(Code.CONTRACT_MISMATCH, plan.planId(), plan.targetCount(), target.ordinal());
      // A dedup key must be a scalar, exactly comparable column (design §3.3.1); ARRAY, OBJECT and UNKNOWN key
      // types are rejected here at describe time, before any row query, not discovered mid-read.
      if (sets.dedupPhysical().contains(physical) && !MultiTargetTypeAdmission.scalarKey(field.type()))
        throw MultiTargetRejection.of(Code.CONTRACT_MISMATCH, plan.planId(), plan.targetCount(), target.ordinal());
      columns.add(new ColumnEvidence(target.ordinal(), logicalName(target, physical), physical, field.type(),
          field.nativeType(), field.nullable(), returned, describedAt, connectionVersion));
    }
    return List.copyOf(columns);
  }

  /** Describe output is keyed by physical name. A duplicate physical name is ambiguous evidence. */
  private static Map<String, Field> index(List<Field> described, Plan plan, int ordinal) {
    if (described == null)
      throw MultiTargetRejection.of(Code.CONTRACT_MISMATCH, plan.planId(), plan.targetCount(), ordinal);
    Map<String, Field> byName = new LinkedHashMap<>();
    for (Field field : described) {
      if (field == null || field.name() == null || byName.put(field.name(), field) != null)
        throw MultiTargetRejection.of(Code.CONTRACT_MISMATCH, plan.planId(), plan.targetCount(), ordinal);
    }
    return byName;
  }

  private static String logicalName(TargetPlan target, String physical) {
    if (target.binding() == null || target.binding().mapping() == null) return null;
    for (FieldMapping mapping : target.binding().mapping())
      if (physical.equals(mapping.physical())) return mapping.logical();
    return null;
  }

  /**
   * Cross-target admission runs over every logical column that enters the actual SELECT output: the projection and
   * the requested sort columns (design §1.2 expectedResultFields). Each target resolves the logical name through its
   * own frozen binding mapping, so two logical names on one physical column (M41) stay legal. The per-target gate in
   * {@link #columns} has already validated every target's own evidence; predicate-only columns are never compared.
   */
  private static void admit(Plan plan, List<TargetEvidence> evidence) {
    for (String logical : resultColumns(plan)) {
      MultiTargetTypeAdmission.Evidence reference = resultEvidence(plan, evidence.get(0), logical);
      for (int ordinal = 1; ordinal < evidence.size(); ordinal++) {
        if (!MultiTargetTypeAdmission.compatible(reference, resultEvidence(plan, evidence.get(ordinal), logical)))
          throw MultiTargetRejection.of(Code.CONTRACT_MISMATCH, plan.planId(), plan.targetCount(), ordinal);
      }
    }
  }

  /** Logical columns of the actual SELECT output in request order: projection first, then sort extras. */
  private static List<String> resultColumns(Plan plan) {
    LinkedHashSet<String> columns = new LinkedHashSet<>(plan.query().fields());
    plan.query().sort().forEach(sort -> columns.add(sort.field()));
    // EXPLICIT_KEY dedup keys also sit in the SELECT output (design §3.3): their admitted types must be consistent
    // across targets under the same §1.2 type table, so they join this comparison instead of a second one.
    if (plan.dedup() == DedupMode.EXPLICIT_KEY) columns.addAll(plan.query().dedupKeys());
    return List.copyOf(columns);
  }

  private static MultiTargetTypeAdmission.Evidence resultEvidence(Plan plan, TargetEvidence target, String logical) {
    String physical = physicalOf(plan.targets().get(target.ordinal()), logical);
    if (physical == null) return null;
    for (ColumnEvidence column : target.columns())
      if (column.resultReturned() && physical.equals(column.physicalName()))
        return new MultiTargetTypeAdmission.Evidence(column.valueType(), column.nativeType());
    return null;
  }

  private static String physicalOf(TargetPlan planned, String logical) {
    if (planned.binding() == null || planned.binding().mapping() == null) return null;
    for (FieldMapping mapping : planned.binding().mapping())
      if (logical.equals(mapping.logical())) return mapping.physical();
    return null;
  }

  private String evidenceJson(List<ColumnEvidence> columns, List<String> uniqueKeyColumns, Plan plan, int ordinal) {
    try {
      // The ORDERED admission evidence is part of what this describe really built, so it is charged in the same
      // local UTF-8 approximation of the plan-level byte pool as the column evidence. An unordered describe keeps
      // exactly the accepted column-evidence document shape.
      if (uniqueKeyColumns.isEmpty()) return json.writeValueAsString(columns);
      return json.writeValueAsString(new EvidenceDocument(columns, uniqueKeyColumns));
    } catch (JsonProcessingException e) {
      throw MultiTargetRejection.of(Code.CONTRACT_MISMATCH, plan.planId(), plan.targetCount(), ordinal);
    }
  }

  /** The locally built evidence document of one target: its column evidence and its admitted unique key columns. */
  private record EvidenceDocument(List<ColumnEvidence> columns, List<String> uniqueKeyColumns) {}

  /**
   * Boundary check: a crossing keeps its priority (cancellation above deadline) and is attributed to the boundary's
   * own target, never inferred from the recorded evidence.
   */
  private static void guard(MultiTargetDescribeBudget budget, Plan plan, int ordinal) {
    try {
      budget.check();
    } catch (MultiTargetRejection rejection) {
      throw MultiTargetRejection.of(rejection.reason(), plan.planId(), plan.targetCount(), ordinal);
    }
  }

  /**
   * The single plan-level terminal record. The stable code passes through untouched: describe contract failures stay
   * REJECTED, cancellation stays CANCELLED, and a discovered version drift keeps {@code MULTI_TARGET_REBINDED} on a
   * FAILED terminal instead of being folded into the generic contract code (design §4).
   */
  private MultiTargetRejection terminal(Plan plan, MultiTargetRejection rejection, int fieldsCalls) {
    Code reason = rejection.reason();
    String action = reason == Code.CANCELLED ? MultiTargetAudit.ACTION_CANCELLED
        : reason == Code.CONTRACT_MISMATCH ? MultiTargetAudit.ACTION_REJECTED : MultiTargetAudit.ACTION_FAILED;
    audit.terminal(action, plan.planId(), plan.datasetId(), plan.targetCount(), rejection.failedOrdinal(),
        reason.code(), fieldsCalls);
    return rejection;
  }

  private static MultiTargetDescribeResult finish(Plan plan, MultiTargetReadRequest request, Attempt attempt,
      int rawBytes, List<TargetFieldSets> fieldSets) {
    return new MultiTargetDescribeResult(plan.planId(), request.mode(), request.dedup(), PlanState.DESCRIBED,
        attempt.fieldsCalls, rawBytes, attempt.evidence, logicalOutput(plan));
  }

  private static List<String> logicalOutput(Plan plan) {
    List<String> output = new ArrayList<>(plan.query().fields());
    output.add(MultiTargetFieldSets.TARGET_COLUMN);
    return List.copyOf(output);
  }

  /** A target whose fields call already happened does not stay DESCRIBED after the plan fails or is cancelled. */
  private static void markStarted(List<TargetEvidence> evidence, TargetState state) {
    for (int index = 0; index < evidence.size(); index++) {
      TargetEvidence current = evidence.get(index);
      evidence.set(index, new TargetEvidence(current.ordinal(), state, current.fieldsCalls(), current.rowQueries(),
          current.columns(), current.compileFields(), current.expectedResultFields(), current.uniqueKeyColumns()));
    }
  }

  /** Targets that never entered describe stay NOT_RUN. Sessions already left the try-with-resources. */
  private static void fillNotRun(Plan plan, List<TargetEvidence> evidence) {
    for (int ordinal = evidence.size(); ordinal < plan.targetCount(); ordinal++)
      evidence.add(new TargetEvidence(ordinal, TargetState.NOT_RUN, 0, 0, List.of(), List.of(), List.of()));
  }

  private static final class Attempt {
    private int fieldsCalls;
    private int uniquenessCalls;
    private final List<TargetEvidence> evidence = new ArrayList<>();
  }
}
