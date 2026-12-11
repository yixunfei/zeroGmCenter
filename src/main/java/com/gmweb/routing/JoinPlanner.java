package com.gmweb.routing;

import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.QuerySafety;
import com.gmweb.model.DataSource;
import com.gmweb.questions.QuestionService;
import com.gmweb.questions.SavedQuerySnapshot;
import com.gmweb.routing.JoinContract.JoinInputRef;
import com.gmweb.routing.JoinContract.JoinRequest;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinPlan.BudgetSpec;
import com.gmweb.routing.JoinPlan.Dependency;
import com.gmweb.routing.JoinPlan.FrozenVersions;
import com.gmweb.routing.JoinPlan.OutputColumn;
import com.gmweb.routing.JoinPlan.SidePlan;
import com.gmweb.routing.JoinRejection.Code;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.FieldMapping;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.FieldPolicyService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/**
 * Builds an immutable bounded-join plan before the first external call
 * (H06-BOUNDED-JOIN-PLAN-IMPLEMENTATION R1, design R3 §1.2/§1.3/§3.1/§5.1/§5.4).
 *
 * <p>Stage order follows the design's request-shape and planning rows: request shape (both sides symmetrically) ->
 * entry {@code query:read} -> readable saved-query snapshot per side -> static contract of both stored inputs ->
 * {@link DatasetAuthorization} per side -> live resolution and verified-cursor capability per side ->
 * {@link DatasetQueryPlanner#prepare} -> {@link DatasetQueryPlanner#requireSame} against the saved stamp -> key policy
 * per side (VIEW + SEARCH + non-masked, every key of every position) -> static per-position key type admission ->
 * normalised duplicate source -> output column identity collision. Any failure rejects the whole plan with one stable
 * code; there is no partial success and both sides are checked by the same rules.</p>
 *
 * <p>Every authorization, visibility, field-policy, resolution, mapping and capability fact comes from the existing
 * services: {@link QuestionService} (tenant row, private/team/project sharing, dataset grant, field policy),
 * {@link DatasetAuthorization}, {@link DatasetRoutingService}, {@link DatasetQueryPlanner},
 * {@link DatasetFieldAccess}, {@link FieldPolicyService}, {@link DatasetResultMapper} and
 * {@link DataConnectionService}. Nothing is re-implemented, no physical object is derived from a request, a zone, a
 * region, a channel or a dataset name, and the old federated preview is never used as an input.</p>
 *
 * <p>Planning opens no connection, calls no {@code fields}, takes no lease, opens no cursor and dispatches no
 * {@code executeQuery}; the only connector interaction is the local catalog lookup that proves a registered connector
 * type. A successful build is {@code PLANNED}: never {@code COMPLETE}, with no row and no continuation.</p>
 */
@Service
public class JoinPlanner {
  /** Static key admission per position (design R3 §1.3): exactly these logical categories may be compared. */
  private static final Set<ValueType> KEY_TYPES = Set.of(ValueType.INTEGER, ValueType.DECIMAL, ValueType.STRING,
      ValueType.BOOLEAN, ValueType.DATE, ValueType.DATETIME);
  /**
   * Verified-cursor admission table (design R3 §3.2). Only MySQL overrides {@code openVerifiedCursor}; every other
   * connector type refuses it by default, so admitting one here would only produce a guaranteed open-time failure.
   */
  private static final Set<ConnectorType> VERIFIED_CURSOR_TYPES = Set.of(ConnectorType.MYSQL);
  private static final List<String> VERSION_DIMENSIONS = List.of("dataset", "route", "binding", "connection");

  private final AuthorizationService authorization;
  private final QuestionService questions;
  private final DatasetAuthorization datasetAuthorization;
  private final DatasetCatalogService catalog;
  private final DatasetRoutingService routing;
  private final DatasetQueryPlanner planner;
  private final DatasetFieldAccess fields;
  private final FieldPolicyService policies;
  private final DatasetResultMapper results;
  private final DataConnectionService connections;
  private final ConnectorCatalog connectors;
  private final JoinAudit audit;

  public JoinPlanner(AuthorizationService authorization, QuestionService questions,
      DatasetAuthorization datasetAuthorization, DatasetCatalogService catalog, DatasetRoutingService routing,
      DatasetQueryPlanner planner, DatasetFieldAccess fields, FieldPolicyService policies, DatasetResultMapper results,
      DataConnectionService connections, ConnectorCatalog connectors, JoinAudit audit) {
    this.authorization = authorization;
    this.questions = questions;
    this.datasetAuthorization = datasetAuthorization;
    this.catalog = catalog;
    this.routing = routing;
    this.planner = planner;
    this.fields = fields;
    this.policies = policies;
    this.results = results;
    this.connections = connections;
    this.connectors = connectors;
    this.audit = audit;
  }

  /** Builds an immutable plan, or refuses the whole request with one stable code and one restricted audit record. */
  public JoinPlan.Plan plan(JoinRequest request) {
    Instant reference = Instant.now();
    Attempt attempt = new Attempt(JoinAudit.newJoinId(), request);
    try {
      JoinRequest shape = shape(attempt);
      entry(attempt);
      SideFacts left = snapshot(attempt, shape.left(), Side.LEFT);
      SideFacts right = snapshot(attempt, shape.right(), Side.RIGHT);
      staticContract(attempt, left, right);
      authorize(attempt, left, right);
      resolve(attempt, left);
      resolve(attempt, right);
      // The verified-cursor admission is a local configuration fact of the resolved source, so it is decided as soon
      // as that identity is known - before the shared compile - exactly as design R3 §1.2 step 8 requires ("refuse at
      // planning time on the same fact, to avoid a describe that could only fail"). It is still a planning-stage
      // refusal with zero external calls, and every other gate keeps its relative order.
      ConnectorFacts leftFacts = capability(attempt, left);
      ConnectorFacts rightFacts = capability(attempt, right);
      compile(attempt, left, reference);
      compile(attempt, right, reference);
      keyPolicy(attempt, left);
      keyPolicy(attempt, right);
      keyTypes(attempt, left, right);
      duplicateSource(attempt, left, right);
      return freeze(attempt, left, leftFacts, right, rightFacts);
    } catch (JoinRejection rejection) {
      audit.rejected(rejection, attempt.request);
      throw rejection;
    }
  }

  /**
   * Request shape of both sides, checked symmetrically before anything is loaded: a legal join type spelling, two
   * present references, an explicitly stated question id and row version per side, 1..3 non-blank key fields per side,
   * equal composite widths and an output limit inside the accepted ceiling. A missing version is a rejection, never a
   * primitive default {@code 0} that would stand for the first save.
   */
  private static JoinRequest shape(Attempt attempt) {
    JoinRequest request = attempt.request;
    if (request == null || request.joinType() == null) throw attempt.reject(Code.REQUEST_INVALID, null);
    reference(attempt, request.left());
    reference(attempt, request.right());
    if (request.left().keyFields().size() != request.right().keyFields().size())
      throw attempt.reject(Code.REQUEST_INVALID, null);
    if (request.outputLimit() < JoinContract.MIN_OUTPUT_LIMIT || request.outputLimit() > JoinContract.MAX_OUTPUT_LIMIT)
      throw attempt.reject(Code.REQUEST_INVALID, null);
    return request;
  }

  private static void reference(Attempt attempt, JoinInputRef reference) {
    if (reference == null || reference.questionId() == null || reference.questionId() <= 0)
      throw attempt.reject(Code.REQUEST_INVALID, null);
    if (reference.questionVersion() == null || reference.questionVersion() < 0)
      throw attempt.reject(Code.REQUEST_INVALID, null);
    List<String> keys = reference.keyFields();
    if (keys == null || keys.size() < JoinContract.MIN_KEY_FIELDS || keys.size() > JoinContract.MAX_KEY_FIELDS)
      throw attempt.reject(Code.REQUEST_INVALID, null);
    for (String key : keys) if (key == null || key.isBlank()) throw attempt.reject(Code.REQUEST_INVALID, null);
  }

  /** The plan entry requires {@code query:read} before any question row, dataset or route is touched. */
  private void entry(Attempt attempt) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null) throw attempt.reject(Code.FORBIDDEN, null);
    try {
      authorization.require(authentication, "query:read");
    } catch (AccessDeniedException denied) {
      throw attempt.reject(Code.FORBIDDEN, null);
    }
  }

  /**
   * One side's saved-query facts: the readable snapshot of the stored definition, stamp and row version, taken from a
   * single loaded row so the readability decision and the version decision can never describe different content. The
   * saved stamp is structurally validated here, before any resolution, so a missing or partial stamp is a re-bind
   * refusal instead of a null that {@link DatasetQueryPlanner#requireSame} would tolerate.
   */
  private SideFacts snapshot(Attempt attempt, JoinInputRef reference, Side side) {
    SavedQuerySnapshot snapshot;
    try {
      snapshot = questions.snapshot(reference.questionId(), reference.questionVersion());
    } catch (AccessDeniedException denied) {
      throw attempt.reject(Code.FORBIDDEN, side);
    } catch (IllegalArgumentException missing) {
      throw attempt.reject(Code.NOT_FOUND, side);
    } catch (IllegalStateException drifted) {
      throw attempt.reject(Code.REBINDED, side);
    }
    return new SideFacts(side, reference, snapshot, savedStamp(attempt, snapshot, side));
  }

  /**
   * The saved execution stamp must be complete and consistent with its own row before it is compared: a null, partial
   * or row-mismatched stamp is refused, so a corrupt stamp can never be turned into an acceptance by comparing
   * {@code null} against whatever resolves now.
   */
  private static ExecutionStamp savedStamp(Attempt attempt, SavedQuerySnapshot snapshot, Side side) {
    ExecutionStamp stamp = snapshot.stamp();
    if (stamp == null || stamp.datasetId() <= 0 || stamp.routeId() <= 0 || stamp.bindingId() <= 0
        || stamp.connectionId() <= 0 || stamp.datasetId() != snapshot.datasetId() || stamp.versions() == null)
      throw attempt.reject(Code.REBINDED, side);
    for (String dimension : VERSION_DIMENSIONS) if (stamp.versions().get(dimension) == null)
      throw attempt.reject(Code.REBINDED, side);
    return stamp;
  }

  /**
   * Static contract of both stored inputs, evaluated for the two sides together so a refusal on the first side can
   * never hide a shape failure of the second: every key field must be a member of that side's saved projection, and the
   * input must be a detail query. An aggregated saved query is refused as a contract mismatch because aggregate joins
   * are outside this slice - the aggregation is never removed to fake a detail input.
   */
  private static void staticContract(Attempt attempt, SideFacts left, SideFacts right) {
    Code leftIssue = contractIssue(left);
    Code rightIssue = contractIssue(right);
    if (leftIssue != null) throw attempt.reject(leftIssue, Side.LEFT);
    if (rightIssue != null) throw attempt.reject(rightIssue, Side.RIGHT);
  }

  private static Code contractIssue(SideFacts facts) {
    PreviewRequest definition = facts.snapshot.definition();
    if (definition == null || definition.fields() == null || definition.fields().isEmpty())
      return Code.CONTRACT_MISMATCH;
    for (String key : facts.reference.keyFields())
      if (!definition.fields().contains(key)) return Code.REQUEST_INVALID;
    if (definition.aggregation() != null) return Code.CONTRACT_MISMATCH;
    return null;
  }

  /**
   * Current dataset authorization per side, through the shared port: an administrator with {@code config:write} keeps
   * the accepted grant short-circuit and nothing else, while every remaining constraint of this slice still applies.
   * A missing or unresolvable scope is a range that cannot be read, not a claim about the caller's identity.
   */
  private void authorize(Attempt attempt, SideFacts left, SideFacts right) {
    for (SideFacts facts : List.of(left, right)) {
      try {
        datasetAuthorization.require(facts.snapshot.datasetId(), facts.snapshot.definition().context());
      } catch (AccessDeniedException denied) {
        throw attempt.reject(Code.FORBIDDEN, facts.side);
      } catch (IllegalArgumentException unresolvable) {
        throw attempt.reject(Code.NOT_FOUND, facts.side);
      }
    }
  }

  /**
   * Live resolution of the saved input's own context. The enforced conditions come from the shared resolution service
   * and are never re-derived here; {@link #compile} then proves the compiled query describes the same source, so the
   * frozen conditions and the frozen query can never belong to two different resolutions.
   */
  private void resolve(Attempt attempt, SideFacts facts) {
    Resolution resolution;
    try {
      resolution = routing.resolve(facts.snapshot.datasetId(), facts.snapshot.definition().context());
    } catch (IllegalStateException refused) {
      throw attempt.reject(missingSourceFact(facts.snapshot) == null ? Code.AMBIGUOUS : Code.NOT_FOUND, facts.side);
    } catch (IllegalArgumentException invalid) {
      throw attempt.reject(Code.NOT_FOUND, facts.side);
    }
    if (!"RESOLVED".equals(resolution.status()) || resolution.route() == null || resolution.binding() == null
        || missingSourceFact(facts.snapshot) != null)
      throw attempt.reject(Code.NOT_FOUND, facts.side);
    facts.resolution = resolution;
    facts.versions = frozenVersions(attempt, resolution, facts.side);
    facts.enforcedFilters = resolution.enforcedFilters() == null ? List.of() : resolution.enforcedFilters();
    facts.mapping = mapping(resolution.binding());
  }

  /**
   * The shared single-target planner compiles the saved input under the current authorization, field policy and
   * connector capability. Its stamp is compared both against this slice's own resolution and against the saved stamp,
   * so identity drift and any of the four version dimensions are refused instead of silently re-binding.
   */
  private void compile(Attempt attempt, SideFacts facts, Instant reference) {
    DatasetQueryPlanner.Prepared prepared;
    try {
      var definition = facts.snapshot.definition();
      prepared = definition.hasRelativeTime()
          ? planner.prepare(facts.snapshot.datasetId(), definition, reference)
          : planner.prepare(facts.snapshot.datasetId(), definition);
    } catch (AccessDeniedException denied) {
      throw attempt.reject(Code.FORBIDDEN, facts.side);
    } catch (IllegalStateException refused) {
      throw attempt.reject(missingSourceFact(facts.snapshot) == null ? Code.AMBIGUOUS : Code.NOT_FOUND, facts.side);
    } catch (IllegalArgumentException invalid) {
      throw attempt.reject(missingSourceFact(facts.snapshot) == null ? Code.CONTRACT_MISMATCH : Code.NOT_FOUND, facts.side);
    }
    if (prepared == null || prepared.physical() == null || prepared.dataset() == null
        || prepared.summary() == null || prepared.physical().aggregation() != null)
      throw attempt.reject(Code.CONTRACT_MISMATCH, facts.side);
    if (drifted(facts, prepared)) throw attempt.reject(Code.REBINDED, facts.side);
    try {
      DatasetQueryPlanner.requireSame(facts.saved, prepared.summary().stamp());
    } catch (IllegalStateException rebound) {
      throw attempt.reject(Code.REBINDED, facts.side);
    }
    facts.prepared = prepared;
    facts.policyStamp = results.datasetPolicyStamp(prepared.dataset());
  }

  /** The two resolutions of one side must be the same source identity and the same four versions. */
  private static boolean drifted(SideFacts facts, DatasetQueryPlanner.Prepared prepared) {
    ExecutionStamp live = prepared.summary().stamp();
    BindingView binding = facts.resolution.binding();
    Map<String, Long> routingVersions = live.routingVersions();
    return live.datasetId() != facts.snapshot.datasetId() || live.routeId() != facts.resolution.route().id()
        || live.bindingId() != binding.id() || live.connectionId() != binding.dataSourceId()
        || routingVersions == null || !routingVersions.equals(facts.resolution.versions());
  }

  /**
   * Local re-check of the source the saved stamp names, used only to keep the stable codes honest after a shared
   * service refused. A named fact that is gone or disabled is NOT_FOUND; a healthy source means the refusal came from
   * the resolution winner or from the stored definition itself.
   */
  private Code missingSourceFact(SavedQuerySnapshot snapshot) {
    try {
      catalog.require(snapshot.datasetId());
      BindingView binding = catalog.view(catalog.requireBinding(snapshot.stamp().bindingId()));
      if (!binding.enabled()) return Code.NOT_FOUND;
      DataSource connection = connections.require(binding.dataSourceId());
      if (!connection.isEnabled()) return Code.NOT_FOUND;
      connections.settings(connection);
      return null;
    } catch (RuntimeException missing) {
      return Code.NOT_FOUND;
    }
  }

  /**
   * Key policy of one side: every key field at every composite position must be viewable, searchable and unmasked
   * through the same shared field-policy port, while the projection, filter and sort decisions of the saved input stay
   * untouched. The shared gate's key argument carries the key fields as additional searched fields and the mask
   * decision comes from the same policy service, because a masked value inside a hash key would leak through match
   * behaviour.
   */
  private void keyPolicy(Attempt attempt, SideFacts facts) {
    PreviewRequest definition = facts.snapshot.definition();
    try {
      fields.require(facts.snapshot.datasetId(), definition.fields(), definition.allFilters(), definition.sort(),
          facts.reference.keyFields());
    } catch (AccessDeniedException refused) {
      throw attempt.reject(Code.CONTRACT_MISMATCH, facts.side);
    }
    for (String key : facts.reference.keyFields()) {
      FieldPolicyService.Decision view = policies.decide(fields.resource(facts.snapshot.datasetId()), key,
          FieldPolicyService.Action.VIEW);
      if (!view.allowed() || view.masked()) throw attempt.reject(Code.CONTRACT_MISMATCH, facts.side);
    }
  }

  /**
   * Static, connection-free key type admission, position by position (design R3 §1.3 static段). The comparison
   * object is the logical {@code ValueType} of the registered key field on each side, so exactly these pairs pass:
   * INTEGER/DECIMAL/STRING/BOOLEAN/DATE/DATETIME against the same category. A cross-category pair (integer
   * {@code 1} against string {@code "1"}, DATE against DATETIME, DECIMAL against INTEGER) and any category outside
   * that set - OBJECT, ARRAY, UNKNOWN, and any column a registration could only name as a binary-float channel -
   * are refused here, because such a pair can never match without a runtime conversion this design forbids.
   *
   * <p>Nothing physical is judged at planning time: the physical {@code nativeType} channel and the DECIMAL
   * {@code (p,s)} descriptor are deliberately not read, compared or parsed. {@link Field} keeps a null
   * {@code nativeType} as a legal legacy/not-yet-described channel, so a missing descriptor is never read as
   * evidence of FLOAT/REAL/DOUBLE - and the JDBC descriptor itself is null for exactly those float columns
   * ({@code JdbcSession.valueType}/{@code JdbcSession.nativeType}), which is why guessing here would refuse legal
   * DECIMAL keys. Two DECIMAL keys with different descriptors, and a DECIMAL against an undescribed DECIMAL, are
   * therefore planned here and left to the independent describe-stage evidence of design R3 §1.3 物理段, which
   * admits a DECIMAL only when its precision and scale are both identical and keeps its own stable refusal. This
   * planner claims no physical equality and no verified type.</p>
   */
  private static void keyTypes(Attempt attempt, SideFacts left, SideFacts right) {
    for (int position = 0; position < left.reference.keyFields().size(); position++) {
      Field leftField = keyField(attempt, left, position);
      Field rightField = keyField(attempt, right, position);
      if (!KEY_TYPES.contains(leftField.type())) throw attempt.reject(Code.CONTRACT_MISMATCH, Side.LEFT);
      if (!KEY_TYPES.contains(rightField.type())) throw attempt.reject(Code.CONTRACT_MISMATCH, Side.RIGHT);
      if (leftField.type() != rightField.type()) throw attempt.reject(Code.CONTRACT_MISMATCH, Side.LEFT);
    }
  }

  private static Field keyField(Attempt attempt, SideFacts facts, int position) {
    String logical = facts.reference.keyFields().get(position);
    try {
      return QuerySafety.field(facts.prepared.dataset().fields(), logical);
    } catch (IllegalArgumentException unknown) {
      throw attempt.reject(Code.CONTRACT_MISMATCH, facts.side);
    }
  }

  /**
   * Connector capability of one side, from local configuration only. The connection must still exist and be enabled,
   * its registered type must be inside the verified-cursor admission table and the local catalog must know it, so a
   * non-MySQL side is refused here with zero external calls and no fallback to {@code openCursor}/{@code read}.
   */
  private ConnectorFacts capability(Attempt attempt, SideFacts facts) {
    Side side = facts.side;
    DataSource connection;
    try {
      connection = connections.require(facts.resolution.binding().dataSourceId());
    } catch (IllegalArgumentException missing) {
      throw attempt.reject(Code.NOT_FOUND, side);
    }
    if (!connection.isEnabled()) throw attempt.reject(Code.NOT_FOUND, side);
    ConnectionSettings settings;
    try {
      settings = connections.settings(connection);
    } catch (IllegalStateException corrupt) {
      throw attempt.reject(Code.NOT_FOUND, side);
    }
    ConnectorType type = settings.databaseType();
    if (type == null || !VERIFIED_CURSOR_TYPES.contains(type)) throw attempt.reject(Code.CURSOR_UNSUPPORTED, side);
    try {
      connectors.require(type);
    } catch (IllegalArgumentException unregistered) {
      throw attempt.reject(Code.CURSOR_UNSUPPORTED, side);
    }
    return new ConnectorFacts(type, settings.timeoutSeconds());
  }

  /**
   * Normalised source identity of both sides: connection, namespace, object and the order-insensitive canonical
   * enforced conditions, built from the self-delimiting tokens of the accepted normalisation helper. No separator
   * inside a field name, operator or value and no list/text boundary can make two different condition sets collide,
   * while candidate order inside an {@code IN} list stays irrelevant. Two sides that resolve to exactly the same range
   * are refused; the same object under different enforced conditions stays legal.
   */
  private static void duplicateSource(Attempt attempt, SideFacts left, SideFacts right) {
    if (sourceKey(left).equals(sourceKey(right))) throw attempt.reject(Code.DUPLICATE_SOURCE, Side.RIGHT);
  }

  private static String sourceKey(SideFacts facts) {
    List<String> conditions = new ArrayList<>();
    for (Filter filter : facts.enforcedFilters) conditions.add(MultiTargetFilterValues.canonical(filter));
    Collections.sort(conditions);
    BindingView binding = facts.resolution.binding();
    return MultiTargetFilterValues.token('J',
        MultiTargetFilterValues.token('I', Long.toString(binding.dataSourceId()))
            + MultiTargetFilterValues.text(binding.namespace())
            + MultiTargetFilterValues.text(binding.object())
            + String.join("", conditions));
  }

  /** Unmodifiable insertion-ordered copy of the resolved logical-to-physical mapping. */
  private static Map<String, String> mapping(BindingView binding) {
    Map<String, String> mapping = new LinkedHashMap<>();
    for (FieldMapping item : binding.mapping()) mapping.put(item.logical(), item.physical());
    return Collections.unmodifiableMap(mapping);
  }

  private static FrozenVersions frozenVersions(Attempt attempt, Resolution resolution, Side side) {
    Map<String, Long> versions = resolution.versions();
    if (versions == null) throw attempt.reject(Code.NOT_FOUND, side);
    for (String dimension : VERSION_DIMENSIONS) if (versions.get(dimension) == null)
      throw attempt.reject(Code.NOT_FOUND, side);
    return new FrozenVersions(versions.get("dataset"), versions.get("route"), versions.get("binding"),
        versions.get("connection"));
  }

  /** Output column identities in fixed order: the left projection as stored, then the right projection prefixed. */
  private static List<OutputColumn> columns(Attempt attempt, SideFacts left, SideFacts right) {
    List<OutputColumn> columns = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (SideFacts facts : List.of(left, right)) {
      for (String logical : facts.snapshot.definition().fields()) {
        String physical = facts.mapping.get(logical);
        if (physical == null) throw attempt.reject(Code.CONTRACT_MISMATCH, facts.side);
        String identity = JoinContract.columnIdentity(facts.side, logical);
        if (!seen.add(identity)) throw attempt.reject(Code.COLUMN_COLLISION, facts.side);
        columns.add(new OutputColumn(identity, facts.side, logical, physical));
      }
    }
    return columns;
  }

  /** Assembles the immutable plan; the digest covers restricted identity facts only. */
  private JoinPlan.Plan freeze(Attempt attempt, SideFacts left, ConnectorFacts leftFacts, SideFacts right,
      ConnectorFacts rightFacts) {
    List<OutputColumn> columns = columns(attempt, left, right);
    BudgetSpec budget = BudgetSpec.initial(attempt.request.outputLimit(), leftFacts.timeoutSeconds(),
        rightFacts.timeoutSeconds());
    SidePlan leftPlan = sidePlan(left, leftFacts);
    SidePlan rightPlan = sidePlan(right, rightFacts);
    JoinPlan.Plan draft = new JoinPlan.Plan(attempt.joinId, JoinContract.STATE_PLANNED, attempt.request.joinType(),
        attempt.request.outputLimit(), columns, budget, leftPlan, rightPlan, "", Instant.now());
    return new JoinPlan.Plan(draft.joinId(), draft.state(), draft.joinType(), draft.outputLimit(), draft.columns(),
        draft.budget(), draft.left(), draft.right(), JoinPlan.digestOf(JoinPlan.canonicalDigestText(draft)),
        draft.createdAt());
  }

  /**
   * One side's frozen facts. {@code previewLimit} is the saved definition's own limit, kept as stored and never
   * rewritten: it is that saved query's preview semantics, not a truncation cap for a complete side read, whose caps
   * are {@link BudgetSpec#probeRows()} and {@link BudgetSpec#buildRows()}.
   */
  private static SidePlan sidePlan(SideFacts facts, ConnectorFacts connector) {
    BindingView binding = facts.resolution.binding();
    DatasetView dataset = facts.prepared.dataset();
    long routeId = facts.resolution.route().id();
    return new SidePlan(facts.side, JoinContract.SIDE_STATUS_NOT_RUN, facts.snapshot.questionId(),
        facts.snapshot.version(), facts.snapshot.datasetId(), facts.snapshot.gameId(), dataset.key(),
        facts.snapshot.definition().context(), routeId, binding.id(), binding.dataSourceId(), binding.namespace(),
        binding.object(), connector.type().name(), connector.timeoutSeconds(),
        new Dependency(routeId, binding.id(), binding.dataSourceId(), facts.versions, facts.policyStamp, true),
        facts.policyStamp, facts.snapshot.definition().fields(), facts.reference.keyFields(),
        facts.reference.keyFields().stream().map(logical -> facts.mapping.get(logical)).toList(), facts.mapping,
        facts.snapshot.definition().filters(), facts.snapshot.definition().sort(), facts.enforcedFilters,
        facts.snapshot.definition().limit(), facts.prepared.physical());
  }

  /** One planning attempt: the correlation id every refusal carries and the request the audit summarises. */
  private record Attempt(String joinId, JoinRequest request) {
    JoinRejection reject(Code code, Side side) { return JoinRejection.of(code, joinId, side); }
  }

  /** Local connector facts of one side; the only connector interaction is the local catalog registration lookup. */
  private record ConnectorFacts(ConnectorType type, int timeoutSeconds) {}

  /** Everything one side contributes, filled in stage by stage and never shared with the other side. */
  private static final class SideFacts {
    private final Side side;
    private final JoinInputRef reference;
    private final SavedQuerySnapshot snapshot;
    private final ExecutionStamp saved;
    private Resolution resolution;
    private DatasetQueryPlanner.Prepared prepared;
    private List<Filter> enforcedFilters = List.of();
    private Map<String, String> mapping = Map.of();
    private String policyStamp = "";
    private FrozenVersions versions;

    SideFacts(Side side, JoinInputRef reference, SavedQuerySnapshot snapshot, ExecutionStamp saved) {
      this.side = side;
      this.reference = reference;
      this.snapshot = snapshot;
      this.saved = saved;
    }
  }
}
