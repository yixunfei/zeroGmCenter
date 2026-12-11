package com.gmweb.routing;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinDescribeResult.SideEvidence;
import com.gmweb.routing.JoinExecuteFailure.Facts;
import com.gmweb.routing.JoinExecuteFailure.SideFacts;
import com.gmweb.routing.MultiTargetContract.DedupMode;
import com.gmweb.routing.MultiTargetContract.ReadMode;
import com.gmweb.routing.MultiTargetReadResult.Continuation;
import com.gmweb.routing.MultiTargetReadResult.TargetReadState;
import com.gmweb.routing.MultiTargetReadResult.TargetReadSummary;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * H07-QUERY-DIAGNOSTICS-FACTORY (R1): pure whitelist projection of the seven already-accepted query fact objects
 * into the caller-safe {@code query-diagnostics/1} diagnostic document (accepted design
 * {@code docs/handoff/designs/H07-QUERY-DIAGNOSTICS-DESIGN-r10.md} §2-§7).
 *
 * <p>Each of the seven public entries accepts exactly one fact object of the matching type and nothing else: no
 * map, no external diagnostic implementation, no request parameters and no fabricated context or limit. The factory
 * does no I/O, holds no shared mutable state and never touches storage, audit, sessions, the network or an
 * executor. The returned document carries only the whitelisted projection: no fact object, no cause and no row
 * value stays reachable from it. Nothing here mounts an endpoint; response assembly is a later slice.</p>
 *
 * <p>Omission follows the two-level rule of design §3.3: a null field is hidden by
 * {@link JsonInclude.Include#NON_NULL} and an empty list is normalized to null before construction (S-5). Closed
 * per-chain code sets and every vocabulary whitelist derive from the source enums and constants (C-6): an accepted
 * code added to a source enum flows into its chain whitelist automatically, a foreign or overridden {@code code()}
 * omits the whole failure section, and a whitelisted-code failure with an unknown stage/state/side omits only that
 * field. {@code message} is always the fixed enum text of {@code reason()}, never an overridden
 * {@code getMessage()} and never a cause string.</p>
 */
public final class QueryDiagnosticsFactory {

  /** Top-level schema version of the projection (design §3.1, M-0). */
  public static final String SCHEMA_VERSION = "query-diagnostics/1";
  /** The only scope this slice emits: one request, one document. */
  public static final String SCOPE = "REQUEST";

  /** Single-target completeness: only the two accepted preview values (design §3.2). */
  private static final Set<String> SINGLE_TARGET_COMPLETENESS = Set.of("PREVIEW_LIMIT", "COMPLETE");
  /** Multi-target completeness: only the one restricted-preview value of the source record. */
  private static final Set<String> MULTI_TARGET_COMPLETENESS =
      Set.of(MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW);
  /** Join-execute completeness: only the single success value of the source record. */
  private static final Set<String> JOIN_EXECUTE_COMPLETENESS = Set.of(JoinExecuteResult.COMPLETE);
  private static final Set<String> READ_MODES = enumNames(ReadMode.class);
  private static final Set<String> DEDUP_MODES = enumNames(DedupMode.class);
  private static final Set<String> TARGET_STATES = enumNames(TargetReadState.class);
  private static final Set<String> SIDES = enumNames(Side.class);
  private static final Set<String> EXECUTE_STATES = enumNames(JoinExecuteFailure.State.class);
  private static final Set<String> DESCRIBE_STATES = enumNames(JoinDescribeFailure.State.class);
  /** Execution-stage vocabulary carried by {@link JoinExecuteFailure#stage()} (design §2.1). */
  private static final Set<String> EXECUTE_STAGES = Set.of(JoinExecuteFailure.STAGE_EXECUTE,
      JoinExecuteFailure.STAGE_OPEN, JoinExecuteFailure.STAGE_BUILD, JoinExecuteFailure.STAGE_PROBE,
      JoinExecuteFailure.STAGE_TERMINAL);
  /** Closed code set of each failure chain, derived from the source enum so it always matches it exactly (C-6). */
  private static final Set<String> MULTI_REJECTION_CODES = Arrays.stream(MultiTargetRejection.Code.values())
      .map(MultiTargetRejection.Code::code).collect(Collectors.toUnmodifiableSet());
  private static final Set<String> JOIN_EXECUTE_CODES = Arrays.stream(JoinExecuteFailure.Code.values())
      .map(JoinExecuteFailure.Code::code).collect(Collectors.toUnmodifiableSet());
  private static final Set<String> JOIN_DESCRIBE_CODES = Arrays.stream(JoinDescribeFailure.Code.values())
      .map(JoinDescribeFailure.Code::code).collect(Collectors.toUnmodifiableSet());
  private static final Set<String> JOIN_PLAN_CODES = Arrays.stream(JoinRejection.Code.values())
      .map(JoinRejection.Code::code).collect(Collectors.toUnmodifiableSet());

  private QueryDiagnosticsFactory() {}

  /** Top-level caller-safe diagnostic document of one request (design §3.2; M-0 field set only). */
  public interface QueryDiagnostics {
    @JsonProperty("schemaVersion") String schemaVersion();
    @JsonProperty("scope") String scope();
    @JsonProperty("targetCount") Integer targetCount();
    @JsonProperty("continuationSupported") Boolean continuationSupported();
    @JsonProperty("completeness") String completeness();
    @JsonProperty("exportable") Boolean exportable();
    @JsonProperty("mode") String mode();
    @JsonProperty("dedup") String dedup();
    @JsonProperty("dedupState") DedupDiagnostics dedupState();
    @JsonProperty("next") ContinuationDiagnostics next();
    @JsonProperty("targets") List<TargetDiagnostics> targets();
    @JsonProperty("failure") FailureDiagnostics failure();
  }

  /** One target entry of a multi-target read, or the single reduced entry of a single-target read. */
  public interface TargetDiagnostics {
    @JsonProperty("ordinal") Integer ordinal();
    @JsonProperty("state") String state();
    @JsonProperty("fieldsCalls") Integer fieldsCalls();
    @JsonProperty("rowQueries") Integer rowQueries();
    @JsonProperty("rows") Long rows();
    @JsonProperty("hasMore") Boolean hasMore();
    @JsonProperty("callFacts") TargetCallFacts callFacts();
  }

  /** The two call-fact counters of one target, kept under their caller-safe names. */
  public interface TargetCallFacts {
    @JsonProperty("fields") Integer fields();
    @JsonProperty("rowQueries") Integer rowQueries();
  }

  /** One side of a join-execute failure: call facts only, never fields, scan or output counts (design §3.2). */
  public interface JoinSideCallFacts {
    @JsonProperty("side") String side();
    @JsonProperty("leaseAttempts") Integer leaseAttempts();
    @JsonProperty("dispatches") Integer dispatches();
    @JsonProperty("rowQueries") Integer rowQueries();
  }

  /** One side of a join-describe failure: describe-stage call facts only, never dispatch or scan counts. */
  public interface JoinSideFacts {
    @JsonProperty("side") String side();
    @JsonProperty("fields") Integer fields();
    @JsonProperty("leaseAttempts") Integer leaseAttempts();
    @JsonProperty("rowQueries") Integer rowQueries();
  }

  /** EXPLICIT_KEY dedup decision of one multi-target read page (design §4.6). */
  public interface DedupDiagnostics {
    @JsonProperty("keys") List<String> keys();
    @JsonProperty("rawRows") Long rawRows();
    @JsonProperty("rawBytes") Long rawBytes();
  }

  /** The caller-visible page pointer of one delivered continuable page (design §4.7). */
  public interface ContinuationDiagnostics {
    @JsonProperty("pageToken") String pageToken();
    @JsonProperty("page") Integer page();
    @JsonProperty("nextPage") Integer nextPage();
  }

  /** The failure half of the success/failure mutex (design §3.2); only the whitelisted fields of its chain. */
  public interface FailureDiagnostics {
    @JsonProperty("code") String code();
    @JsonProperty("message") String message();
    @JsonProperty("side") String side();
    @JsonProperty("stage") String stage();
    @JsonProperty("ordinal") Integer ordinal();
    @JsonProperty("state") String state();
    @JsonProperty("joinId") String joinId();
    @JsonProperty("planId") String planId();
    @JsonProperty("fieldsCalls") Integer fieldsCalls();
    @JsonProperty("leaseAttempts") Integer leaseAttempts();
    @JsonProperty("rowQueries") Integer rowQueries();
    @JsonProperty("usedBytes") Long usedBytes();
    @JsonProperty("sideFacts") List<JoinSideCallFacts> sideFacts();
    @JsonProperty("describeSideFacts") List<JoinSideFacts> describeSideFacts();
    @JsonProperty("failedTargetOrdinal") Integer failedTargetOrdinal();
    @JsonProperty("failedTargetCount") Integer failedTargetCount();
  }

  /**
   * Single-target read preview (design §3.2): one reduced target entry carrying only the delivered row count and
   * the truncation flag; no ordinal, state, call facts, continuation, mode, dedup or failure ever appears.
   */
  public static QueryDiagnostics forSingleTarget(ReadResult result) {
    TargetDiagnostics target = new TargetValue(null, null, null, null, (long) result.rows().size(),
        result.truncated(), null);
    return new DiagnosticsValue(1, false, whitelisted(result.completeness(), SINGLE_TARGET_COMPLETENESS),
        false, null, null, null, null, List.of(target), null);
  }

  /**
   * Multi-target read success (design §3.2-§3.4, §4.5-§4.7): full per-target entries in source order with the real
   * 0-based ordinals; {@code next} only from {@code result.continuation()} with the 1-based source page sequence
   * passed through unchanged; {@code dedupState} only for EXPLICIT_KEY with non-empty registered keys, reporting
   * the result's own cumulative raw counters.
   */
  public static QueryDiagnostics forMultiTargetRead(MultiTargetReadResult result) {
    List<TargetDiagnostics> targets = new ArrayList<>();
    for (TargetReadSummary summary : result.targets()) {
      targets.add(new TargetValue(summary.ordinal(), whitelistedName(summary.state(), TARGET_STATES),
          summary.fieldsCalls(), summary.rowQueries(), (long) summary.rows(), summary.hasMore(),
          new TargetCallFactsValue(summary.fieldsCalls(), summary.rowQueries())));
    }
    DedupDiagnostics dedupState = null;
    if (result.dedup() == DedupMode.EXPLICIT_KEY && !result.dedupKeys().isEmpty()) {
      dedupState = new DedupValue(List.copyOf(result.dedupKeys()), (long) result.rawRows(), (long) result.rawBytes());
    }
    ContinuationDiagnostics next = null;
    Continuation continuation = result.continuation();
    if (continuation != null) {
      next = new ContinuationValue(continuation.token(), continuation.page(), continuation.nextPage());
    }
    return new DiagnosticsValue(result.targets().size(), result.continuationSupported(),
        whitelisted(result.completeness(), MULTI_TARGET_COMPLETENESS), result.exportable(),
        whitelistedName(result.mode(), READ_MODES), whitelistedName(result.dedup(), DEDUP_MODES),
        dedupState, next, targets, null);
  }

  /**
   * Multi-target plan rejection (design §4.4): the closed 15-code chain; both ordinals keep the real 0-based value
   * and only {@code NO_TARGET_ORDINAL} omits them; a non-empty planId is projected as-is. There is no count source
   * here, so no budget or usage field appears.
   */
  public static QueryDiagnostics forMultiTargetRejection(MultiTargetRejection rejection) {
    return new DiagnosticsValue(rejection.targetCount(), null, null, null, null, null, null, null, null,
        multiTargetRejectionFailure(rejection));
  }

  /**
   * Bounded-join execute success (design §3.2): the whole-preview claim of the one successful terminal; no target
   * entries, no continuation and no scan or output counts ever leave this slice.
   */
  public static QueryDiagnostics forJoinExecute(JoinExecuteResult result) {
    return new DiagnosticsValue(2, null, whitelisted(result.completeness(), JOIN_EXECUTE_COMPLETENESS),
        result.exportable(), null, null, null, null, null, null);
  }

  /** Bounded-join execute failure (design §3.2, §4.2, §6): the closed 10-code chain with stage and side facts. */
  public static QueryDiagnostics forJoinExecuteFailure(JoinExecuteFailure failure) {
    return new DiagnosticsValue(2, null, null, null, null, null, null, null, null, executeFailure(failure));
  }

  /** Bounded-join describe failure (design §3.2, §4.4.2, §4.5): the closed 7-code chain with describe facts. */
  public static QueryDiagnostics forJoinDescribeFailure(JoinDescribeFailure failure) {
    return new DiagnosticsValue(2, null, null, null, null, null, null, null, null, describeFailure(failure));
  }

  /**
   * Bounded-join plan rejection (design §4.4.1): the closed 9-code chain; only code, the fixed message, a non-empty
   * joinId and a real side may appear - never stage, state, counts or side facts.
   */
  public static QueryDiagnostics forJoinPlanRejection(JoinRejection rejection) {
    return new DiagnosticsValue(2, null, null, null, null, null, null, null, null, planRejectionFailure(rejection));
  }

  /** Whole-failure omission when the presented code is outside the closed multi-target chain (C-6). */
  private static FailureDiagnostics multiTargetRejectionFailure(MultiTargetRejection rejection) {
    String code = rejection.code();
    MultiTargetRejection.Code reason = rejection.reason();
    if (reason == null || code == null || !MULTI_REJECTION_CODES.contains(code)) return null;
    Integer ordinal = rejection.failedOrdinal() == MultiTargetRejection.NO_TARGET_ORDINAL
        ? null : rejection.failedOrdinal();
    return new FailureValue(code, reason.message(), null, null, ordinal, null, null, nonEmpty(rejection.planId()),
        null, null, null, null, null, null, ordinal, rejection.targetCount());
  }

  /**
   * Execute chain (design §6): real two sides prove the global counters real even when they are zero (Pair A); an
   * empty or otherwise unproven sides shape makes the zero counters unprovable, so the side section and the global
   * counters are omitted while code, stage, state and a non-empty joinId stay (Pair B); a real-two-sides failure
   * with an empty joinId omits only the identifier (Pair C). The joinId is never the criterion.
   */
  private static FailureDiagnostics executeFailure(JoinExecuteFailure failure) {
    String code = failure.code();
    JoinExecuteFailure.Code reason = failure.reason();
    if (reason == null || code == null || !JOIN_EXECUTE_CODES.contains(code)) return null;
    Facts facts = failure.facts();
    boolean realTwoSides = facts != null && facts.sides() != null && facts.sides().size() == 2;
    Integer fieldsCalls = null;
    Integer leaseAttempts = null;
    Integer rowQueries = null;
    List<JoinSideCallFacts> sideFacts = null;
    if (realTwoSides) {
      fieldsCalls = facts.fieldsCalls();
      leaseAttempts = facts.leaseAttempts();
      rowQueries = facts.rowQueries();
      List<JoinSideCallFacts> sides = new ArrayList<>();
      for (SideFacts side : facts.sides()) {
        sides.add(new JoinSideCallFactsValue(whitelistedName(side.side(), SIDES), side.leaseAttempts(),
            side.dispatches(), side.rowQueries()));
      }
      sideFacts = sides;
    }
    return new FailureValue(code, reason.message(), whitelistedName(failure.failedSide(), SIDES),
        whitelisted(failure.stage(), EXECUTE_STAGES), null, whitelistedName(failure.state(), EXECUTE_STATES),
        nonEmpty(failure.joinId()), null, fieldsCalls, leaseAttempts, rowQueries, null, sideFacts, null, null, null);
  }

  /** Describe chain (design §4.4.2/§4.5): real global counters as-is; usedBytes only when it is a real spend. */
  private static FailureDiagnostics describeFailure(JoinDescribeFailure failure) {
    String code = failure.code();
    JoinDescribeFailure.Code reason = failure.reason();
    if (reason == null || code == null || !JOIN_DESCRIBE_CODES.contains(code)) return null;
    List<JoinSideFacts> describeSideFacts = null;
    if (failure.sides() != null && !failure.sides().isEmpty()) {
      List<JoinSideFacts> sides = new ArrayList<>();
      for (SideEvidence evidence : failure.sides()) {
        sides.add(new JoinSideFactsValue(whitelistedName(evidence.side(), SIDES), evidence.fieldsCalls(),
            evidence.leaseAttempts(), evidence.rowQueries()));
      }
      describeSideFacts = sides;
    }
    return new FailureValue(code, reason.message(), whitelistedName(failure.failedSide(), SIDES), null, null,
        whitelistedName(failure.state(), DESCRIBE_STATES), nonEmpty(failure.joinId()), null,
        failure.fieldsCalls(), failure.leaseAttempts(), failure.rowQueries(),
        failure.usedBytes() > 0 ? (long) failure.usedBytes() : null, null, describeSideFacts, null, null);
  }

  /** Plan chain (design §4.4.1): only code, the fixed message, a non-empty joinId and a real side may appear. */
  private static FailureDiagnostics planRejectionFailure(JoinRejection rejection) {
    String code = rejection.code();
    JoinRejection.Code reason = rejection.reason();
    if (reason == null || code == null || !JOIN_PLAN_CODES.contains(code)) return null;
    return new FailureValue(code, reason.message(), whitelistedName(rejection.failedSide(), SIDES), null, null,
        null, nonEmpty(rejection.joinId()), null, null, null, null, null, null, null, null, null);
  }

  private static <E extends Enum<E>> Set<String> enumNames(Class<E> type) {
    return Arrays.stream(type.getEnumConstants()).map(Enum::name).collect(Collectors.toUnmodifiableSet());
  }

  /** Field-level omission (C-6): a vocabulary value outside its whitelist hides only its own field. */
  private static String whitelisted(String value, Set<String> whitelist) {
    return value != null && whitelist.contains(value) ? value : null;
  }

  private static String whitelistedName(Enum<?> value, Set<String> whitelist) {
    return value != null ? whitelisted(value.name(), whitelist) : null;
  }

  /** Identity projection for identifiers: a null or empty identifier is omitted, never echoed blank. */
  private static String nonEmpty(String value) {
    return value != null && !value.isEmpty() ? value : null;
  }

  /** S-5: an empty list is normalized to null before construction so NON_NULL hides the property. */
  private static <T> List<T> copyOrNull(List<T> values) {
    return values == null || values.isEmpty() ? null : List.copyOf(values);
  }

  /** Immutable top-level document; lists are defensive copies and empty lists were normalized away (S-5/Z-6). */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private static final class DiagnosticsValue implements QueryDiagnostics {
    private final Integer targetCount;
    private final Boolean continuationSupported;
    private final String completeness;
    private final Boolean exportable;
    private final String mode;
    private final String dedup;
    private final DedupDiagnostics dedupState;
    private final ContinuationDiagnostics next;
    private final List<TargetDiagnostics> targets;
    private final FailureDiagnostics failure;

    private DiagnosticsValue(Integer targetCount, Boolean continuationSupported, String completeness,
        Boolean exportable, String mode, String dedup, DedupDiagnostics dedupState, ContinuationDiagnostics next,
        List<TargetDiagnostics> targets, FailureDiagnostics failure) {
      this.targetCount = targetCount;
      this.continuationSupported = continuationSupported;
      this.completeness = completeness;
      this.exportable = exportable;
      this.mode = mode;
      this.dedup = dedup;
      this.dedupState = dedupState;
      this.next = next;
      this.targets = copyOrNull(targets);
      this.failure = failure;
    }

    @Override @JsonProperty("schemaVersion") public String schemaVersion() { return SCHEMA_VERSION; }
    @Override @JsonProperty("scope") public String scope() { return SCOPE; }
    @Override @JsonProperty("targetCount") public Integer targetCount() { return targetCount; }
    @Override @JsonProperty("continuationSupported") public Boolean continuationSupported() {
      return continuationSupported;
    }
    @Override @JsonProperty("completeness") public String completeness() { return completeness; }
    @Override @JsonProperty("exportable") public Boolean exportable() { return exportable; }
    @Override @JsonProperty("mode") public String mode() { return mode; }
    @Override @JsonProperty("dedup") public String dedup() { return dedup; }
    @Override @JsonProperty("dedupState") public DedupDiagnostics dedupState() { return dedupState; }
    @Override @JsonProperty("next") public ContinuationDiagnostics next() { return next; }
    @Override @JsonProperty("targets") public List<TargetDiagnostics> targets() { return targets; }
    @Override @JsonProperty("failure") public FailureDiagnostics failure() { return failure; }
  }

  /** Immutable target entry; the single-target form leaves every field but rows/hasMore null. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private static final class TargetValue implements TargetDiagnostics {
    private final Integer ordinal;
    private final String state;
    private final Integer fieldsCalls;
    private final Integer rowQueries;
    private final Long rows;
    private final Boolean hasMore;
    private final TargetCallFacts callFacts;

    private TargetValue(Integer ordinal, String state, Integer fieldsCalls, Integer rowQueries, Long rows,
        Boolean hasMore, TargetCallFacts callFacts) {
      this.ordinal = ordinal;
      this.state = state;
      this.fieldsCalls = fieldsCalls;
      this.rowQueries = rowQueries;
      this.rows = rows;
      this.hasMore = hasMore;
      this.callFacts = callFacts;
    }

    @Override @JsonProperty("ordinal") public Integer ordinal() { return ordinal; }
    @Override @JsonProperty("state") public String state() { return state; }
    @Override @JsonProperty("fieldsCalls") public Integer fieldsCalls() { return fieldsCalls; }
    @Override @JsonProperty("rowQueries") public Integer rowQueries() { return rowQueries; }
    @Override @JsonProperty("rows") public Long rows() { return rows; }
    @Override @JsonProperty("hasMore") public Boolean hasMore() { return hasMore; }
    @Override @JsonProperty("callFacts") public TargetCallFacts callFacts() { return callFacts; }
  }

  /** Immutable target call facts. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private static final class TargetCallFactsValue implements TargetCallFacts {
    private final Integer fields;
    private final Integer rowQueries;

    private TargetCallFactsValue(Integer fields, Integer rowQueries) {
      this.fields = fields;
      this.rowQueries = rowQueries;
    }

    @Override @JsonProperty("fields") public Integer fields() { return fields; }
    @Override @JsonProperty("rowQueries") public Integer rowQueries() { return rowQueries; }
  }

  /** Immutable dedup decision; keys are a defensive copy and never empty by construction (C-3). */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private static final class DedupValue implements DedupDiagnostics {
    private final List<String> keys;
    private final Long rawRows;
    private final Long rawBytes;

    private DedupValue(List<String> keys, Long rawRows, Long rawBytes) {
      this.keys = List.copyOf(keys);
      this.rawRows = rawRows;
      this.rawBytes = rawBytes;
    }

    @Override @JsonProperty("keys") public List<String> keys() { return keys; }
    @Override @JsonProperty("rawRows") public Long rawRows() { return rawRows; }
    @Override @JsonProperty("rawBytes") public Long rawBytes() { return rawBytes; }
  }

  /** Immutable page pointer; the source page sequence is passed through unchanged (no off-by-one). */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private static final class ContinuationValue implements ContinuationDiagnostics {
    private final String pageToken;
    private final Integer page;
    private final Integer nextPage;

    private ContinuationValue(String pageToken, Integer page, Integer nextPage) {
      this.pageToken = pageToken;
      this.page = page;
      this.nextPage = nextPage;
    }

    @Override @JsonProperty("pageToken") public String pageToken() { return pageToken; }
    @Override @JsonProperty("page") public Integer page() { return page; }
    @Override @JsonProperty("nextPage") public Integer nextPage() { return nextPage; }
  }

  /** Immutable execute-side call facts: no fields, no scan counts, no output counts (design §3.2). */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private static final class JoinSideCallFactsValue implements JoinSideCallFacts {
    private final String side;
    private final Integer leaseAttempts;
    private final Integer dispatches;
    private final Integer rowQueries;

    private JoinSideCallFactsValue(String side, Integer leaseAttempts, Integer dispatches, Integer rowQueries) {
      this.side = side;
      this.leaseAttempts = leaseAttempts;
      this.dispatches = dispatches;
      this.rowQueries = rowQueries;
    }

    @Override @JsonProperty("side") public String side() { return side; }
    @Override @JsonProperty("leaseAttempts") public Integer leaseAttempts() { return leaseAttempts; }
    @Override @JsonProperty("dispatches") public Integer dispatches() { return dispatches; }
    @Override @JsonProperty("rowQueries") public Integer rowQueries() { return rowQueries; }
  }

  /** Immutable describe-side call facts: no dispatches and no scan dimension (design §3.2). */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private static final class JoinSideFactsValue implements JoinSideFacts {
    private final String side;
    private final Integer fields;
    private final Integer leaseAttempts;
    private final Integer rowQueries;

    private JoinSideFactsValue(String side, Integer fields, Integer leaseAttempts, Integer rowQueries) {
      this.side = side;
      this.fields = fields;
      this.leaseAttempts = leaseAttempts;
      this.rowQueries = rowQueries;
    }

    @Override @JsonProperty("side") public String side() { return side; }
    @Override @JsonProperty("fields") public Integer fields() { return fields; }
    @Override @JsonProperty("leaseAttempts") public Integer leaseAttempts() { return leaseAttempts; }
    @Override @JsonProperty("rowQueries") public Integer rowQueries() { return rowQueries; }
  }

  /**
   * Immutable failure projection. Every chain populates only its own whitelisted fields; the message stored here
   * is the fixed enum text taken at construction time, so neither an overridden {@code getMessage()} nor a cause
   * can leak through the document.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private static final class FailureValue implements FailureDiagnostics {
    private final String code;
    private final String message;
    private final String side;
    private final String stage;
    private final Integer ordinal;
    private final String state;
    private final String joinId;
    private final String planId;
    private final Integer fieldsCalls;
    private final Integer leaseAttempts;
    private final Integer rowQueries;
    private final Long usedBytes;
    private final List<JoinSideCallFacts> sideFacts;
    private final List<JoinSideFacts> describeSideFacts;
    private final Integer failedTargetOrdinal;
    private final Integer failedTargetCount;

    private FailureValue(String code, String message, String side, String stage, Integer ordinal, String state,
        String joinId, String planId, Integer fieldsCalls, Integer leaseAttempts, Integer rowQueries,
        Long usedBytes, List<JoinSideCallFacts> sideFacts, List<JoinSideFacts> describeSideFacts,
        Integer failedTargetOrdinal, Integer failedTargetCount) {
      this.code = code;
      this.message = message;
      this.side = side;
      this.stage = stage;
      this.ordinal = ordinal;
      this.state = state;
      this.joinId = joinId;
      this.planId = planId;
      this.fieldsCalls = fieldsCalls;
      this.leaseAttempts = leaseAttempts;
      this.rowQueries = rowQueries;
      this.usedBytes = usedBytes;
      this.sideFacts = copyOrNull(sideFacts);
      this.describeSideFacts = copyOrNull(describeSideFacts);
      this.failedTargetOrdinal = failedTargetOrdinal;
      this.failedTargetCount = failedTargetCount;
    }

    @Override @JsonProperty("code") public String code() { return code; }
    @Override @JsonProperty("message") public String message() { return message; }
    @Override @JsonProperty("side") public String side() { return side; }
    @Override @JsonProperty("stage") public String stage() { return stage; }
    @Override @JsonProperty("ordinal") public Integer ordinal() { return ordinal; }
    @Override @JsonProperty("state") public String state() { return state; }
    @Override @JsonProperty("joinId") public String joinId() { return joinId; }
    @Override @JsonProperty("planId") public String planId() { return planId; }
    @Override @JsonProperty("fieldsCalls") public Integer fieldsCalls() { return fieldsCalls; }
    @Override @JsonProperty("leaseAttempts") public Integer leaseAttempts() { return leaseAttempts; }
    @Override @JsonProperty("rowQueries") public Integer rowQueries() { return rowQueries; }
    @Override @JsonProperty("usedBytes") public Long usedBytes() { return usedBytes; }
    @Override @JsonProperty("sideFacts") public List<JoinSideCallFacts> sideFacts() { return sideFacts; }
    @Override @JsonProperty("describeSideFacts") public List<JoinSideFacts> describeSideFacts() {
      return describeSideFacts;
    }
    @Override @JsonProperty("failedTargetOrdinal") public Integer failedTargetOrdinal() {
      return failedTargetOrdinal;
    }
    @Override @JsonProperty("failedTargetCount") public Integer failedTargetCount() { return failedTargetCount; }
  }
}
