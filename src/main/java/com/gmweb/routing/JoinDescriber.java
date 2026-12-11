package com.gmweb.routing;

import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.QuerySafety;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinDescribeFailure.Code;
import com.gmweb.routing.JoinDescribeResult.KeyEvidence;
import com.gmweb.routing.JoinDescribeResult.SideEvidence;
import com.gmweb.routing.JoinPlan.Plan;
import com.gmweb.routing.JoinPlan.SidePlan;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.security.AuthorizationService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * The internal DESCRIBING stage of a bounded join (H06-BOUNDED-JOIN-DESCRIBE-IMPLEMENTATION R1, design R3 §1.3 物理段
 * / §3.1 / §3.2 / §3.4 / §3.5 / §5.1 / §5.2).
 *
 * <p>The only input is an accepted {@link JoinPlanner} plan. Nothing is re-parsed, re-planned or re-resolved from a
 * request here: both sides' frozen mapping, actual SELECT projection, key order, source identity and dependency are
 * consumed as they were planned, and every authorization, policy, resolution, connection and connector decision stays
 * in the services that already own it. A direct {@link JoinPlanner#plan} call still performs zero data-source calls -
 * this stage is only reachable by a caller that already holds a plan.</p>
 *
 * <p>Each side spends at most one {@code Session.fields()} call on the connection the plan already resolved, and only
 * after a live review of that side's frozen dependency (current authorization, connection enabling, the four versions
 * and the policy stamp). The dependency is reviewed again after the call, so a drift that happened while the metadata
 * call was in flight is still refused - with the {@code fields} attempt it really made. No cursor is opened, no
 * {@code executeQuery} is dispatched and no business row is read: this stage is metadata only.</p>
 *
 * <p>The stage's own facts are never rounded: a side refused before its call counts {@code fields=0}, a side whose call
 * failed counts {@code fields=1}, {@code rowQueries} is the real {@code 0}, and one shared deadline
 * ({@code min} of both frozen connection timeouts and the caller's window) plus one bounded metadata byte pool govern
 * every side. Cancellation outranks the deadline, the deadline outranks the byte budget, and exactly reaching a cap is
 * admitted while one more byte is not. Every metadata resource this stage opens is closed on every path, and a close
 * failure never overwrites a higher-priority stable failure nor leaks driver detail.</p>
 *
 * <p>Nothing here publishes anything: there is no HTTP entry, no preview and no audit record. A describe-time refusal
 * is {@code REJECTED} with {@code fields=1} - never "zero external calls" - and the future executor owns the single
 * {@code JOIN_STARTED} before the first lease/{@code fields} and the one terminal record after the resources are closed
 * and the dependency reviewed again.</p>
 */
@Service
public class JoinDescriber {
  /**
   * Conservative initial ceiling of the metadata byte pool (design R3 §3.4/§5.4 describe row). It bounds the evidence
   * this stage constructs locally, exactly like the accepted multi-target describe pool, and is not a claim about
   * driver wire bytes or about any supported table size.
   */
  static final int METADATA_BYTES = MultiTargetDescribeBudget.PREVIEW_RAW_BYTES;
  /** The one unsigned channel the design admits for an INTEGER key (design R3 §1.3 物理段). */
  private static final String UNSIGNED_BIGINT = "BIGINT UNSIGNED";
  private static final Pattern DECIMAL = Pattern.compile("DECIMAL\\((\\d+),(\\d+)\\)");

  private final DatasetCatalogService catalog;
  private final DatasetRoutingService routing;
  private final DatasetResultMapper results;
  private final DataConnectionService connections;
  private final DatasetAuthorization datasetAuthorization;
  private final AuthorizationService authorization;

  /** Single injection constructor: component discovery must have exactly one candidate. */
  public JoinDescriber(DatasetCatalogService catalog, DatasetRoutingService routing, DatasetResultMapper results,
      DataConnectionService connections, DatasetAuthorization datasetAuthorization, AuthorizationService authorization) {
    this.catalog = catalog;
    this.routing = routing;
    this.results = results;
    this.connections = connections;
    this.datasetAuthorization = datasetAuthorization;
    this.authorization = authorization;
  }

  /**
   * Source of the {@code describedAt} evidence stamp: the real clock in production. A package-private fixture may pin
   * one known moment so the byte-boundary test charges deterministic evidence; it is not a Spring injection point and no
   * second constructor is added.
   */
  private Supplier<Instant> describedAtSource = Instant::now;

  /** Test fixture only: pins the evidence stamp source. */
  void describeAt(Supplier<Instant> source) { describedAtSource = source; }

  /** Describes both sides of an accepted plan with the conservative metadata byte ceiling. */
  public JoinDescribeResult describe(Plan plan, Duration window, AtomicBoolean cancelled) {
    return describe(plan, window, METADATA_BYTES, cancelled);
  }

  /**
   * Runs the stage and returns its immutable result, or fails with the stable code and the facts the attempt really
   * made. The shape of the plan is checked before anything else, so a plan that never was {@code PLANNED} cannot reach a
   * repository read, a lease or a {@code fields} call.
   */
  public JoinDescribeResult describe(Plan plan, Duration window, int byteLimit, AtomicBoolean cancelled) {
    return describe(plan, () -> budget(plan, window, byteLimit, cancelled));
  }

  JoinDescribeResult describe(Plan plan, MultiTargetDescribeBudget shared) {
    return describe(plan, () -> shared);
  }

  private JoinDescribeResult describe(Plan plan, Supplier<MultiTargetDescribeBudget> createBudget) {
    Attempt attempt = new Attempt(plan == null ? "" : plan.joinId());
    MultiTargetDescribeBudget budget = null;
    try {
      requirePlanned(plan);
      budget = createBudget.get();
      JoinDependencyGuard review = new JoinDependencyGuard(plan, catalog, routing, results, connections,
          datasetAuthorization, authorization);
      SideEvidence left = describeSide(plan, Side.LEFT, review, budget, attempt);
      SideEvidence right = describeSide(plan, Side.RIGHT, review, budget, attempt);
      guard(budget, Side.RIGHT);
      admitKeys(left, right, budget);
      return new JoinDescribeResult(plan.joinId(), JoinDescribeResult.STATE_DESCRIBING, left, right,
          attempt.fieldsCalls, attempt.leaseAttempts, 0, budget.usedBytes());
    } catch (JoinDescribeFailure failure) {
      throw failureOf(attempt, budget, failure.reason(), failure.failedSide(), failure.getCause());
    } catch (RuntimeException unexpected) {
      throw failureOf(attempt, budget, Code.SOURCE_FAILED, null, unexpected);
    }
  }

  /**
   * The only plan shape this stage accepts: an accepted, deeply frozen plan with two sides of equal, non-empty
   * composite key widths and a compiled physical query per side. Anything else is a stable contract refusal with zero
   * external calls - it is never re-planned here and never repaired by guessing.
   */
  private static void requirePlanned(Plan plan) {
    if (plan == null || !JoinContract.STATE_PLANNED.equals(plan.state()) || plan.left() == null
        || plan.right() == null || plan.left().physicalQuery() == null || plan.right().physicalQuery() == null
        || plan.left().keyFields().isEmpty()
        || plan.left().keyFields().size() != plan.right().keyFields().size()) {
      throw refuse(null, Code.CONTRACT_MISMATCH, null, null);
    }
  }

  /**
   * One shared deadline and one byte pool for the whole stage. The ceiling is the smaller of both <em>frozen</em>
   * connection timeouts, so building the budget reads no configuration and cannot itself drift; the caller's window
   * still caps it. A window or ceiling this stage cannot serve is a stable contract refusal.
   */
  private static MultiTargetDescribeBudget budget(Plan plan, Duration window, int byteLimit, AtomicBoolean cancelled) {
    long ceiling = Math.min(plan.left().timeoutSeconds(), plan.right().timeoutSeconds());
    if (ceiling <= 0L) throw refuse(null, Code.CONTRACT_MISMATCH, null, null);
    Duration cap = Duration.ofSeconds(ceiling);
    Duration shared = window == null ? cap : (window.compareTo(cap) <= 0 ? window : cap);
    try {
      return new MultiTargetDescribeBudget(shared, byteLimit, cancelled);
    } catch (IllegalArgumentException unservable) {
      throw refuse(null, Code.CONTRACT_MISMATCH, null, unservable);
    }
  }

  /**
   * One side, one {@code fields} call, one lease. The dependency is reviewed before the lease and again after the call,
   * the budget is checked before the lease, after the lease, after the call and around the evidence charge, and the
   * lease is closed on every path. The attempt's own counters are recorded before each external call, so a failure
   * after the call keeps {@code fields=1} and a failure before it keeps {@code fields=0}.
   */
  private SideEvidence describeSide(Plan plan, Side side, JoinDependencyGuard review, MultiTargetDescribeBudget budget,
      Attempt attempt) {
    SidePlan frozen = plan.side(side);
    boolean charged = false;
    try {
      JoinDependencyGuard.Verified before = review.verify(side);
      guard(budget, side);
      ConnectorSessions.Lease lease = acquire(frozen, side, budget, attempt);
      SideEvidence evidence;
      try (lease) {
        guard(budget, side);
        attempt.countedFields(side);
        List<Field> described = lease.session().fields(frozen.namespace(), frozen.object());
        guard(budget, side);
        JoinDependencyGuard.Verified after = review.verify(side);
        evidence = sideEvidence(frozen, before.dataset(), described, after.connectionVersion(), side, budget,
            attempt);
        charge(evidence, side, budget, attempt);
        charged = true;
      } catch (JoinDescribeFailure failure) {
        throw failure;
      } catch (Exception failure) {
        // The only ordinary failure that can escape a completed body is the lease close of already charged evidence;
        // every ordinary failure of the body itself is this side's describe contract refusal.
        throw refuse(budget, charged ? Code.SOURCE_FAILED : Code.CONTRACT_MISMATCH, side, failure);
      }
      attempt.record(evidence);
      return evidence;
    } catch (JoinDescribeFailure failure) {
      attempt.markStarted(side, failure.reason() == Code.CANCELLED ? JoinDescribeResult.SIDE_CANCELLED
          : JoinDescribeResult.SIDE_FAILED);
      throw failure;
    } catch (RuntimeException failure) {
      attempt.markStarted(side, JoinDescribeResult.SIDE_FAILED);
      throw refuse(budget, Code.SOURCE_FAILED, side, failure);
    }
  }

  /** The side's lease. The attempt is counted before the call, so a refused acquisition stays one real attempt. */
  private ConnectorSessions.Lease acquire(SidePlan frozen, Side side, MultiTargetDescribeBudget budget,
      Attempt attempt) {
    try {
      attempt.countedLease(side);
      return connections.lease(frozen.dependency().connectionId());
    } catch (JoinDescribeFailure failure) {
      throw failure;
    } catch (Exception failure) {
      throw refuse(budget, Code.SOURCE_FAILED, side, failure);
    }
  }

  /**
   * One side's evidence from the columns the single call returned. Compile columns and SELECT result columns are kept
   * apart: every compiled column of the frozen query must exist in the evidence, only the columns that really enter the
   * SELECT output must additionally prove their own type, and a predicate-only or sort-only column is never compared
   * across sides.
   */
  private SideEvidence sideEvidence(SidePlan frozen, DatasetView live, List<Field> described, long connectionVersion,
      Side side, MultiTargetDescribeBudget budget, Attempt attempt) {
    Map<String, Field> byName = index(described, side, budget);
    FieldSets sets = FieldSets.of(frozen, side, budget);
    for (String physical : sets.compile()) {
      Field field = byName.get(physical);
      if (field == null || field.type() == null
          || (sets.result().contains(physical) && !MultiTargetTypeAdmission.describable(
              new MultiTargetTypeAdmission.Evidence(field.type(), field.nativeType())))) {
        throw refuse(budget, Code.CONTRACT_MISMATCH, side, null);
      }
    }
    return new SideEvidence(side, JoinDescribeResult.SIDE_DESCRIBED, attempt.fieldsOf(side), attempt.leasesOf(side), 0,
        described.size(), connectionVersion, describedAtSource.get(), keys(frozen, sets, byName, live, side, budget),
        List.copyOf(described));
  }

  /** Describe output is keyed by physical name. A duplicate or nameless column is ambiguous evidence. */
  private static Map<String, Field> index(List<Field> described, Side side, MultiTargetDescribeBudget budget) {
    if (described == null) throw refuse(budget, Code.CONTRACT_MISMATCH, side, null);
    Map<String, Field> byName = new LinkedHashMap<>();
    for (Field field : described) {
      if (field == null || field.name() == null || field.name().isBlank() || byName.put(field.name(), field) != null) {
        throw refuse(budget, Code.CONTRACT_MISMATCH, side, null);
      }
    }
    return byName;
  }

  /**
   * The key evidence of one side, position by position in the frozen key order. A key must be a member of this side's
   * frozen projection, must be the single physical column its frozen binding maps it to, must really appear in this
   * side's SELECT output, and must exist in the describe evidence with the same logical type the version-verified
   * registration declares. A missing column, a mapping that disagrees with the frozen key column, a key that only
   * exists among predicate columns, two key positions claiming one physical column, a logical/physical type mismatch or
   * evidence the column itself cannot prove are all the same stable refusal - before any row query.
   */
  private static List<KeyEvidence> keys(SidePlan frozen, FieldSets sets, Map<String, Field> byName, DatasetView live,
      Side side, MultiTargetDescribeBudget budget) {
    List<String> logical = frozen.keyFields();
    List<String> columns = frozen.physicalKeyColumns();
    if (columns.size() != logical.size()) throw refuse(budget, Code.CONTRACT_MISMATCH, side, null);
    List<KeyEvidence> keys = new ArrayList<>(logical.size());
    List<String> claimed = new ArrayList<>(logical.size());
    for (int position = 0; position < logical.size(); position++) {
      String name = logical.get(position);
      String physical = frozen.fieldMapping().get(name);
      if (name == null || name.isBlank() || physical == null || physical.isBlank()
          || !physical.equals(columns.get(position)) || !frozen.projection().contains(name)
          || !sets.result().contains(physical) || claimed.contains(physical)) {
        throw refuse(budget, Code.CONTRACT_MISMATCH, side, null);
      }
      claimed.add(physical);
      ValueType logicalType = logicalType(live, name, side, budget);
      Field physicalField = byName.get(physical);
      if (physicalField == null || physicalField.type() != logicalType
          || !MultiTargetTypeAdmission.describable(
              new MultiTargetTypeAdmission.Evidence(physicalField.type(), physicalField.nativeType()))) {
        throw refuse(budget, Code.CONTRACT_MISMATCH, side, null);
      }
      keys.add(new KeyEvidence(position, name, physical, logicalType, physicalField.type(),
          physicalField.nativeType(), physicalField.nullable(), true));
    }
    return List.copyOf(keys);
  }

  /** The registered logical type of one key, read from the dataset row whose version the dependency review matched. */
  private static ValueType logicalType(DatasetView live, String logical, Side side, MultiTargetDescribeBudget budget) {
    if (live == null || live.fields() == null) throw refuse(budget, Code.CONTRACT_MISMATCH, side, null);
    try {
      Field registered = QuerySafety.field(live.fields(), logical);
      if (registered.type() == null) throw refuse(budget, Code.CONTRACT_MISMATCH, side, null);
      return registered.type();
    } catch (IllegalArgumentException unknown) {
      throw refuse(budget, Code.CONTRACT_MISMATCH, side, unknown);
    }
  }

  /**
   * The cross-side physical key admission of design R3 §1.3, position by position: two INTEGER keys only in the same
   * channel (both legacy signed, or both {@code BIGINT UNSIGNED}), two DECIMAL keys only with strictly identical
   * {@code DECIMAL(p,s)} descriptors, and the same category for STRING, BOOLEAN, DATE and DATETIME. Every per-column
   * gate has already run, so a binary float reported through the logical DECIMAL channel - whose descriptor is null and
   * therefore not a strict {@code DECIMAL(p,s)} - can never pass here. The compared side is the one that carries the
   * mismatch, exactly as the accepted cross-target admission attributes it.
   */
  private static void admitKeys(SideEvidence left, SideEvidence right, MultiTargetDescribeBudget budget) {
    if (left.keys().size() != right.keys().size()) throw refuse(budget, Code.CONTRACT_MISMATCH, Side.RIGHT, null);
    for (int position = 0; position < left.keys().size(); position++) {
      KeyEvidence reference = left.keyAt(position);
      KeyEvidence compared = right.keyAt(position);
      if (reference.logicalType() != compared.logicalType() || !comparable(reference, compared)) {
        throw refuse(budget, Code.CONTRACT_MISMATCH, Side.RIGHT, null);
      }
    }
  }

  private static boolean comparable(KeyEvidence left, KeyEvidence right) {
    return switch (left.logicalType()) {
      case INTEGER -> sameChannel(left.nativeType(), right.nativeType());
      case DECIMAL -> sameDecimal(left.nativeType(), right.nativeType());
      case STRING, BOOLEAN, DATE, DATETIME -> true;
      default -> false;
    };
  }

  /** Both sides legacy signed, or both unsigned; one signed and one unsigned never matches. */
  private static boolean sameChannel(String left, String right) {
    if (left == null && right == null) return true;
    return left != null && left.equals(right) && UNSIGNED_BIGINT.equals(left);
  }

  /** DECIMAL is admitted only when precision and scale are both identical; a missing descriptor is not DECIMAL. */
  private static boolean sameDecimal(String left, String right) {
    if (left == null || right == null) return false;
    Matcher leftMatch = DECIMAL.matcher(left);
    Matcher rightMatch = DECIMAL.matcher(right);
    if (!leftMatch.matches() || !rightMatch.matches()) return false;
    return leftMatch.group(1).equals(rightMatch.group(1)) && leftMatch.group(2).equals(rightMatch.group(2));
  }

  /**
   * Charges the evidence this stage actually constructed, as the local UTF-8 length of its canonical text - not driver
   * wire bytes. The check runs before the charge and the overflow adjudicates itself, so an overlapping cancellation or
   * a crossed deadline keeps the higher priority while exactly reaching the pool is admitted and one more byte is not.
   */
  private void charge(SideEvidence evidence, Side side, MultiTargetDescribeBudget budget, Attempt attempt) {
    guard(budget, side);
    int bytes = evidenceText(evidence).getBytes(StandardCharsets.UTF_8).length;
    if (budget.exceeds(bytes)) throw refuse(budget, Code.BUDGET, side, null);
    budget.charge(bytes);
  }

  /**
   * Canonical text of one side's constructed evidence. It is local accounting input only: it is measured, never
   * published, and no part of it may reach a caller-visible message or a restricted audit summary.
   */
  private static String evidenceText(SideEvidence evidence) {
    StringBuilder text = new StringBuilder()
        .append(MultiTargetFilterValues.token('J', evidence.side().name()))
        .append(MultiTargetFilterValues.text(evidence.sideStatus()))
        .append(evidence.fieldsCalls()).append(',').append(evidence.leaseAttempts()).append(',')
        .append(evidence.rowQueries()).append(',').append(evidence.describedColumns()).append(',')
        .append(evidence.connectionVersion()).append(',')
        .append(MultiTargetFilterValues.text(String.valueOf(evidence.describedAt())));
    for (KeyEvidence key : evidence.keys()) {
      text.append(MultiTargetFilterValues.token('K', key.position() + "/" + key.logicalName() + "/" + key.physicalName()
          + "/" + key.logicalType() + "/" + key.physicalType() + "/" + key.nativeType() + "/" + key.nullable() + "/"
          + key.resultColumn()));
    }
    return text.toString();
  }

  /**
   * The pre/post-call and pre-charge gate. The shared budget port answers cancellation before a crossed deadline; the
   * answer is re-adjudicated here so the stage's own code, side and counters travel with it, and the crossing is
   * attributed to the side whose boundary it is.
   */
  private static void guard(MultiTargetDescribeBudget budget, Side side) {
    try {
      budget.check();
    } catch (MultiTargetRejection crossing) {
      throw refuse(budget, crossing.reason() == MultiTargetRejection.Code.CANCELLED ? Code.CANCELLED : Code.TIMEOUT,
          side, crossing);
    }
  }

  /** One internal refusal carrying only its stable code and side; the outer entry completes it with this attempt. */
  private static JoinDescribeFailure refuse(MultiTargetDescribeBudget budget, Code candidate, Side side,
      Throwable cause) {
    return new JoinDescribeFailure(adjudicate(budget, candidate), "", side, 0, 0, 0, 0, List.of(), cause);
  }

  /**
   * One terminal code per overlapped fact (design R3 §5.2): caller cancellation above a crossed deadline, the deadline
   * above the byte budget, the byte budget above a drift or revocation, and the ordinary failures last. A fact the
   * candidate already is never downgraded.
   */
  private static Code adjudicate(MultiTargetDescribeBudget budget, Code candidate) {
    if (budget == null) return candidate;
    if (budget.cancelled() && rank(candidate) < rank(Code.CANCELLED)) return Code.CANCELLED;
    if (budget.deadlineCrossed() && rank(candidate) < rank(Code.TIMEOUT)) return Code.TIMEOUT;
    return candidate;
  }

  private static int rank(Code code) {
    return switch (code) {
      case CANCELLED -> 4;
      case TIMEOUT -> 3;
      case BUDGET -> 2;
      case REBINDED, REVOKED -> 1;
      default -> 0;
    };
  }

  /** The one failure that leaves this stage: the adjudicated code plus the facts the attempt really made. */
  private static JoinDescribeFailure failureOf(Attempt attempt, MultiTargetDescribeBudget budget, Code candidate,
      Side side, Throwable cause) {
    return JoinDescribeFailure.of(adjudicate(budget, candidate), attempt.joinId, side, attempt.fieldsCalls,
        attempt.leaseAttempts, 0, budget == null ? 0 : budget.usedBytes(), attempt.sides(), cause);
  }

  /**
   * One attempt's real facts. A side whose describe already started is recorded with the calls it actually made instead
   * of falling back to {@code NOT_RUN}, and a side that entered describe is never re-marked after its evidence was
   * built.
   */
  private static final class Attempt {
    private final String joinId;
    private int fieldsCalls;
    private int leaseAttempts;
    private final Map<Side, Integer> sideFields = new EnumMap<>(Side.class);
    private final Map<Side, Integer> sideLeases = new EnumMap<>(Side.class);
    private final Map<Side, SideEvidence> evidence = new EnumMap<>(Side.class);

    Attempt(String joinId) { this.joinId = joinId == null ? "" : joinId; }

    void countedFields(Side side) { fieldsCalls++; sideFields.merge(side, 1, Integer::sum); }
    void countedLease(Side side) { leaseAttempts++; sideLeases.merge(side, 1, Integer::sum); }
    int fieldsOf(Side side) { return sideFields.getOrDefault(side, 0); }
    int leasesOf(Side side) { return sideLeases.getOrDefault(side, 0); }

    void record(SideEvidence facts) { evidence.put(facts.side(), facts); }

    /** A side whose call already happened keeps its real count; a recorded side is never downgraded. */
    void markStarted(Side side, String status) {
      if (evidence.containsKey(side)) return;
      evidence.put(side, new SideEvidence(side, status, fieldsOf(side), leasesOf(side), 0, 0, 0, null, List.of(),
          List.of()));
    }

    /** Per-side facts in {@code LEFT, RIGHT} order; a side that never entered describe stays {@code NOT_RUN}. */
    List<SideEvidence> sides() {
      List<SideEvidence> all = new ArrayList<>(2);
      for (Side side : Side.values()) {
        SideEvidence facts = evidence.get(side);
        all.add(facts == null
            ? new SideEvidence(side, JoinContract.SIDE_STATUS_NOT_RUN, 0, 0, 0, 0, 0, null, List.of(), List.of())
            : facts);
      }
      return List.copyOf(all);
    }
  }

  /**
   * One side's frozen column sets, derived from the plan's compiled read request and never from a re-planned query: the
   * SELECT result columns are exactly the frozen {@code ReadRequest.fields}, and the compile columns add every predicate
   * and sort column - a column the query only orders by is compile-needed, but it never becomes a SELECT output column
   * merely by being sorted on.
   */
  private record FieldSets(List<String> result, List<String> compile, Map<String, String> logicalByPhysical) {
    static FieldSets of(SidePlan frozen, Side side, MultiTargetDescribeBudget budget) {
      ReadRequest query = frozen.physicalQuery();
      if (query == null || query.fields() == null || query.fields().isEmpty()) {
        throw refuse(budget, Code.CONTRACT_MISMATCH, side, null);
      }
      LinkedHashSet<String> result = new LinkedHashSet<>(query.fields());
      LinkedHashSet<String> compile = new LinkedHashSet<>(result);
      if (query.sort() != null) for (Sort sort : query.sort()) compile.add(sort.field());
      if (query.filters() != null) for (Filter filter : query.filters()) compile.add(filter.field());
      if (query.filterGroup() != null) for (Filter filter : query.filterGroup().leaves()) compile.add(filter.field());
      for (String physical : compile) if (physical == null || physical.isBlank()) {
        throw refuse(budget, Code.CONTRACT_MISMATCH, side, null);
      }
      return new FieldSets(List.copyOf(result), List.copyOf(compile), reverse(frozen, side, budget));
    }

    /** Physical column to its first registered logical name; two logical names on one column stay legal. */
    private static Map<String, String> reverse(SidePlan frozen, Side side, MultiTargetDescribeBudget budget) {
      Map<String, String> byPhysical = new LinkedHashMap<>();
      for (Map.Entry<String, String> entry : frozen.fieldMapping().entrySet()) {
        if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null
            || entry.getValue().isBlank()) throw refuse(budget, Code.CONTRACT_MISMATCH, side, null);
        byPhysical.putIfAbsent(entry.getValue(), entry.getKey());
      }
      return byPhysical;
    }
  }
}
