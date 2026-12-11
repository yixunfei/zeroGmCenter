package com.gmweb.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataConnector;
import com.gmweb.datasource.DataContract.Capability;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.model.DataSource;
import com.gmweb.model.FieldPolicy;
import com.gmweb.model.Game;
import com.gmweb.model.Team;
import com.gmweb.model.TeamMember;
import com.gmweb.model.User;
import com.gmweb.questions.DashboardCardRepository;
import com.gmweb.questions.DatasetQuestion;
import com.gmweb.questions.DatasetQuestionRepository;
import com.gmweb.questions.QuestionAccess;
import com.gmweb.questions.QuestionFavoriteRepository;
import com.gmweb.questions.QuestionService;
import com.gmweb.questions.QuestionVisualizationRepository;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.DecryptionGrantRepository;
import com.gmweb.repo.FieldPolicyRepository;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.TeamMemberRepository;
import com.gmweb.repo.TeamRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.routing.JoinContract.JoinInputRef;
import com.gmweb.routing.JoinContract.JoinRequest;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinPlan.FrozenVersions;
import com.gmweb.routing.JoinPlan.Plan;
import com.gmweb.routing.JoinRejection.Code;
import com.gmweb.routing.RoutingContract.BindingForm;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.Distribution;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.FieldMapping;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import com.gmweb.service.FieldPolicyService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Authorization component test of the join planning slice (H06-BOUNDED-JOIN-PLAN-IMPLEMENTATION R1, design R3 §1.2).
 *
 * <p>Unlike the mocked contract test, this wires the <em>real</em> {@link QuestionService}, {@link QuestionAccess},
 * {@link DatasetAuthorization}, {@link DatasetCatalogService}, {@link DatasetRoutingService},
 * {@link DatasetQueryPlanner}, {@link DatasetFieldAccess}, {@link FieldPolicyService}, {@link ConnectorCatalog} and
 * {@link JoinAudit} chain over in-memory storage adapters. Sharing, team membership, dataset grants, tenant isolation,
 * the game boundary, field policies and the four version dimensions are therefore decided by production code and not by
 * a stub that returns {@code true}. Only the storage boundary (repositories), the permission lookup and the local
 * connection configuration are substituted, and the single registered connector fails the test if planning ever tries
 * to open a connection.</p>
 */
class JoinPlannerAccessComponentTest {
  private static final long TENANT = 1L;
  private static final long GAME = 1L;
  private static final long LEFT_DATASET = 7L;
  private static final long RIGHT_DATASET = 8L;
  private static final long LEFT_QUESTION = 11L;
  private static final long RIGHT_QUESTION = 12L;
  private static final long LEFT_ROUTE = 101L;
  private static final long RIGHT_ROUTE = 102L;
  private static final long LEFT_BINDING = 201L;
  private static final long RIGHT_BINDING = 202L;
  private static final long LEFT_CONNECTION = 51L;
  private static final long RIGHT_CONNECTION = 52L;
  private static final Context CTX = new Context(null, null, null, null);
  private static final List<Field> FIELDS = List.of(new Field("player_id", ValueType.STRING, null, false),
      new Field("name", ValueType.STRING, null, false));
  private static final List<Long> QUESTION_READS = new ArrayList<>();

  private final RoutingJson json = new RoutingJson(new ObjectMapper());
  private final Map<Long, DatasetQuestion> questionRows = new LinkedHashMap<>();
  private final Map<Long, Dataset> datasetRows = new LinkedHashMap<>();
  private final Map<Long, DatasetBinding> bindingRows = new LinkedHashMap<>();
  private final Map<Long, DatasetRoute> routeRows = new LinkedHashMap<>();
  private final Map<Long, DataSource> connectionRows = new LinkedHashMap<>();
  private final Map<Long, ConnectorType> connectionTypes = new LinkedHashMap<>();
  private final Map<Long, List<DatasetGrant>> grantRows = new LinkedHashMap<>();
  private final Map<String, FieldPolicy> fieldPolicies = new LinkedHashMap<>();
  private final List<TeamMember> teamMembers = new ArrayList<>();
  private final Set<String> permissions = new LinkedHashSet<>();
  private final AtomicInteger questionLookups = new AtomicInteger();
  private CountingConnector connector;
  private DataConnectionService connections;
  private AuditService audit;
  private JoinPlanner join;
  private DatasetQuestion leftRow;
  private DatasetQuestion rightRow;
  private User reader;
  private Team team;

  @BeforeEach void setUp() {
    TenantContext.set(TENANT);
    TenantContext.setActor("owner");
    QUESTION_READS.clear();
    permissions.add("query:read");
    AuthorizationService authorization = mock(AuthorizationService.class);
    when(authorization.has(any(), anyString())).thenAnswer(call -> permissions.contains(call.getArgument(1)));
    org.mockito.Mockito.doAnswer(call -> {
      if (!permissions.contains(call.getArgument(1))) throw new AccessDeniedException("Missing permission");
      return null;
    }).when(authorization).require(any(), anyString());
    UserRepository users = mock(UserRepository.class);
    TeamRepository teams = mock(TeamRepository.class);
    TeamMemberRepository members = mock(TeamMemberRepository.class);
    FieldPolicyRepository policies = mock(FieldPolicyRepository.class);
    DecryptionGrantRepository decryption = mock(DecryptionGrantRepository.class);
    GameRepository games = mock(GameRepository.class);
    GameEnvironmentRepository environments = mock(GameEnvironmentRepository.class);
    ZoneRepository zones = mock(ZoneRepository.class);
    DatasetRepository datasets = mock(DatasetRepository.class);
    DatasetBindingRepository bindings = mock(DatasetBindingRepository.class);
    DatasetRouteRepository routes = mock(DatasetRouteRepository.class);
    DatasetGrantRepository datasetGrants = mock(DatasetGrantRepository.class);
    DatasetQuestionRepository questions = mock(DatasetQuestionRepository.class);
    connections = mock(DataConnectionService.class);
    audit = mock(AuditService.class);
    connector = new CountingConnector();

    RoutingContextService contexts = new RoutingContextService(games, environments, zones,
        mock(ProjectDimensionRepository.class));
    var events = mock(org.springframework.context.ApplicationEventPublisher.class);
    DatasetCatalogService catalog = new DatasetCatalogService(datasets, bindings, routes, contexts, json,
        mock(DataAccessService.class), audit, mock(TransactionTemplate.class), events);
    DatasetRoutingService routing = new DatasetRoutingService(routes, catalog, contexts, connections, json, audit, events);
    FieldPolicyService fieldPoliciesService = new FieldPolicyService(policies, decryption, authorization, events);
    DatasetFieldAccess fields = new DatasetFieldAccess(fieldPoliciesService);
    DatasetAuthorization datasetAuthorization = new DatasetAuthorization(datasetGrants, catalog, contexts, json,
        authorization, users, teams, members, audit, events);
    ConnectorCatalog connectors = new ConnectorCatalog(List.of(connector));
    DatasetQueryPlanner queryPlanner = new DatasetQueryPlanner(datasetAuthorization, catalog, routing, fields, connectors);
    join = new JoinPlanner(authorization, new QuestionService(questions, mock(QuestionFavoriteRepository.class),
        mock(QuestionVisualizationRepository.class), mock(DashboardCardRepository.class),
        new QuestionAccess(users, teams, members, authorization, datasetAuthorization, fields), catalog,
        queryPlanner, mock(DatasetQueryService.class), contexts, json, audit, null, null, DatasetQueryPlanner.NESTED_GROUP_VERSION), datasetAuthorization, catalog, routing,
        queryPlanner, fields, fieldPoliciesService, new DatasetResultMapper(fieldPoliciesService, fields), connections,
        connectors, new JoinAudit(audit));

    seed(games, users, teams, members, policies, decryption, datasetGrants, questions, datasets, bindings, routes);
    when(connections.require(anyLong())).thenAnswer(call -> connection(call.getArgument(0)));
    when(connections.settings(any(DataSource.class)))
        .thenAnswer(call -> settings((DataSource) call.getArgument(0)));
    authenticate("owner");
  }

  @AfterEach void clearContext() {
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  // ---------------------------------------------------------------- P3: sharing, tenant, game, grants

  @Test void anOwnerWithBothGrantsPlansBothSidesWithoutAnyExternalCall() throws Exception {
    Plan plan = join.plan(request());

    assertThat(plan.state()).isEqualTo(JoinContract.STATE_PLANNED);
    assertThat(plan.side(Side.LEFT).questionId()).isEqualTo(LEFT_QUESTION);
    assertThat(plan.side(Side.LEFT).datasetId()).isEqualTo(LEFT_DATASET);
    assertThat(plan.side(Side.LEFT).object()).isEqualTo("player");
    assertThat(plan.side(Side.LEFT).namespace()).isEqualTo("gamedb");
    assertThat(plan.side(Side.LEFT).dependency().versions()).isEqualTo(new FrozenVersions(1L, 1L, 1L, 1L));
    assertThat(plan.side(Side.RIGHT).object()).isEqualTo("reward");
    assertThat(plan.side(Side.RIGHT).policyStamp()).isNotBlank();
    assertThat(plan.columns()).extracting(column -> column.identity())
        .containsExactly("player_id", "name", "right.player_id", "right.name");
    assertThat(plan.side(Side.LEFT).fieldMapping()).containsEntry("player_id", "player_id");
    assertThat(plan.budget().outputRows()).isEqualTo(20L);
    assertThat(connector.opens()).isZero();
    assertThat(questionLookups).hasValue(2);
    assertThat(QUESTION_READS).containsExactly(LEFT_QUESTION, RIGHT_QUESTION);
    verify(connections, never()).lease(anyLong());
    verify(connections, never()).requireEnabled(anyLong());
    verify(audit, never()).record(anyString(), anyString(), anyString(), anyString());
  }

  @Test void aPrivateQueryOfAnotherUserIsForbiddenAndDisclosesNothing() {
    authenticate("reader");
    leftRow.setVisibility("PRIVATE");

    assertRejected(Code.FORBIDDEN, Side.LEFT);

    leftRow.setVisibility("PROJECT");
    rightRow.setVisibility("PRIVATE");
    assertRejected(Code.FORBIDDEN, Side.RIGHT);
  }

  @Test void teamSharingNeedsAnActiveMembershipOfTheSameGame() {
    authenticate("reader");
    leftRow.setVisibility("TEAM");
    leftRow.setTeamId(team.getId());
    teamMembers.add(member(team.getId(), reader.getId(), true));

    assertThat(join.plan(request())).isNotNull();

    teamMembers.get(0).setEnabled(false);
    assertRejected(Code.FORBIDDEN, Side.LEFT);
  }

  @Test void anotherTenantsRowIsNotFoundAndNeverDisclosesExistence() {
    TenantContext.set(99L);

    assertRejected(Code.NOT_FOUND, Side.LEFT);

    assertThatThrownBy(() -> join.plan(request())).hasMessage(Code.NOT_FOUND.message());
    assertThat(QUESTION_READS).isEmpty();
  }

  @Test void anotherGamesSelectionIsNotFound() {
    TenantContext.setGame(2L);

    assertRejected(Code.NOT_FOUND, Side.LEFT);
  }

  @Test void aCallerWithoutQueryReadIsForbiddenBeforeAnyRowIsLoaded() {
    permissions.clear();

    assertRejected(Code.FORBIDDEN, null);

    assertThat(questionLookups).hasValue(0);
  }

  @Test void aMissingGrantOnOneSideIsForbidden() {
    grantRows.remove(RIGHT_DATASET);

    assertRejected(Code.FORBIDDEN, Side.RIGHT);
  }

  /** The administrator short-circuit only skips grant matching: every other gate still applies. */
  @Test void anAdministratorWithConfigWritePlansWithoutAGrantButStillFacesEveryOtherGate() {
    grantRows.clear();
    permissions.add("config:write");
    permissions.add("query:manage");
    authenticate("admin");

    assertThat(join.plan(request())).isNotNull();

    leftRow.setVersion(7L);
    assertRejected(Code.REBINDED, Side.LEFT);
  }

  // ---------------------------------------------------------------- P3: saved version and the four dimensions

  @Test void anOldSavedRowVersionIsARebindRefusal() {
    rightRow.setVersion(4L);

    assertRejected(Code.REBINDED, Side.RIGHT);
  }

  @Test void everyOneOfTheFourVersionDimensionsDriftIsRefused() {
    datasetRows.get(LEFT_DATASET).setVersion(9L);
    assertRejected(Code.REBINDED, Side.LEFT);

    datasetRows.get(LEFT_DATASET).setVersion(1L);
    routeRows.get(LEFT_DATASET).setVersion(9L);
    assertRejected(Code.REBINDED, Side.LEFT);

    routeRows.get(LEFT_DATASET).setVersion(1L);
    bindingRows.get(LEFT_BINDING).setVersion(9L);
    assertRejected(Code.REBINDED, Side.LEFT);

    bindingRows.get(LEFT_BINDING).setVersion(1L);
    connectionRows.get(LEFT_CONNECTION).setConfigVersion(9L);
    assertRejected(Code.REBINDED, Side.LEFT);

    assertThat(connector.opens()).isZero();
  }

  @Test void anEmptyOrCorruptSavedStampIsRefusedInsteadOfBeingAccepted() {
    leftRow.setStampJson("");
    assertRejected(Code.REBINDED, Side.LEFT);

    leftRow.setStampJson("null");
    assertRejected(Code.REBINDED, Side.LEFT);

    leftRow.setStampJson("{\"datasetId\":7}");
    assertRejected(Code.REBINDED, Side.LEFT);

    assertThat(connector.opens()).isZero();
  }

  /** One loaded row answers both the readability decision and the version decision: one read per side, no second read. */
  @Test void theSnapshotAndTheVersionCheckUseTheSameLoadedContent() {
    assertThat(join.plan(request())).isNotNull();

    assertThat(QUESTION_READS).containsExactly(LEFT_QUESTION, RIGHT_QUESTION);
    assertThat(questionLookups).hasValue(2);
  }

  // ---------------------------------------------------------------- P4: the real field-policy chain

  @Test void aMaskedOrUnsearchableKeyIsRefusedByTheRealFieldPolicyChain() {
    fieldPolicy("dataset:7", "player_id", null, null, true);
    assertRejected(Code.CONTRACT_MISMATCH, Side.LEFT);

    fieldPolicy("dataset:7", "player_id", null, "users:manage", false);
    assertRejected(Code.CONTRACT_MISMATCH, Side.LEFT);

    fieldPolicies.remove("dataset:7:player_id");
    fieldPolicy("dataset:8", "player_id", null, "users:manage", false);
    assertRejected(Code.CONTRACT_MISMATCH, Side.RIGHT);

    fieldPolicies.clear();
    assertThat(join.plan(request())).isNotNull();
  }

  /**
   * A key that is not viewable at all makes the saved definition itself unreadable, so the accepted readability gate
   * refuses it before the key policy is ever reached. The stable code is therefore FORBIDDEN, not CONTRACT_MISMATCH.
   */
  @Test void aKeyThatCannotBeViewedAtAllMakesTheSavedQueryUnreadable() {
    fieldPolicy("dataset:7", "player_id", "users:manage", null, false);

    assertRejected(Code.FORBIDDEN, Side.LEFT);
  }

  @Test void aNonMysqlSideIsRefusedByTheRealCatalogAndConfiguration() {
    connectionTypes.put(RIGHT_CONNECTION, ConnectorType.HTTP_JSON);

    assertRejected(Code.CURSOR_UNSUPPORTED, Side.RIGHT);

    assertThat(connector.opens()).isZero();
    verify(connections, never()).lease(anyLong());
  }

  @Test void twoIdenticalNormalisedSourcesAreRefused() {
    bindingRows.get(RIGHT_BINDING).setDataSourceId(LEFT_CONNECTION);
    bindingRows.get(RIGHT_BINDING).setDefinitionJson(bindingJson(RIGHT_DATASET, LEFT_CONNECTION, "player"));
    rightRow.setStampJson(stampJson(RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, LEFT_CONNECTION));

    assertRejected(Code.DUPLICATE_SOURCE, Side.RIGHT);

    assertThat(connector.opens()).isZero();
  }

  /** A key outside the saved projection is a request refusal attributed to that side, before any resolution. */
  @Test void aKeyOutsideTheSavedProjectionIsARequestRefusal() {
    JoinRequest request = new JoinRequest(JoinType.INNER, new JoinInputRef(LEFT_QUESTION, 0L, List.of("absent")),
        new JoinInputRef(RIGHT_QUESTION, 0L, List.of("player_id")), 20);

    assertThatThrownBy(() -> join.plan(request)).satisfies(thrown -> {
      JoinRejection rejection = (JoinRejection) thrown;
      assertThat(rejection.code()).isEqualTo(Code.REQUEST_INVALID.code());
      assertThat(rejection.failedSide()).isEqualTo(Side.LEFT);
    });
    assertThat(connector.opens()).isZero();
  }

  // ---------------------------------------------------------------- storage adapters

  private void seed(GameRepository games, UserRepository users, TeamRepository teams, TeamMemberRepository members,
      FieldPolicyRepository policies, DecryptionGrantRepository decryption, DatasetGrantRepository datasetGrants,
      DatasetQuestionRepository questions, DatasetRepository datasets, DatasetBindingRepository bindings,
      DatasetRouteRepository routes) {
    Game game = new Game();
    game.setId(GAME);
    game.setTenantId(TENANT);
    game.setGameKey("game-a");
    game.setName("Game A");
    game.setEnabled(true);
    when(games.findByTenantIdAndId(TENANT, GAME)).thenReturn(Optional.of(game));
    user(users, 101L, "owner", "OPERATOR");
    reader = user(users, 102L, "reader", "OPERATOR");
    user(users, 103L, "admin", "ADMIN");
    team = new Team();
    team.setId(5L);
    team.setTenantId(TENANT);
    team.setGameId(GAME);
    team.setName("Operations");
    team.setEnabled(true);
    when(teams.findByTenantIdAndId(TENANT, 5L)).thenReturn(Optional.of(team));
    when(members.findByTenantIdAndTeamIdAndUserId(anyLong(), anyLong(), anyLong()))
        .thenAnswer(call -> teamMembers.stream()
            .filter(item -> item.getTeamId().equals(call.getArgument(1)) && item.getUserId().equals(call.getArgument(2)))
            .findFirst());
    when(members.findByTenantIdAndUserIdAndEnabledTrue(anyLong(), anyLong()))
        .thenAnswer(call -> teamMembers.stream().filter(item -> item.getUserId().equals(call.getArgument(1)))
            .filter(TeamMember::isEnabled).toList());
    when(policies.findByTenantIdAndResourceKindAndFieldName(anyLong(), anyString(), anyString()))
        .thenAnswer(call -> {
          FieldPolicy policy = fieldPolicies.get(call.getArgument(1) + ":" + call.getArgument(2));
          return Optional.ofNullable(policy);
        });
    when(decryption.findByTenantIdAndResourceKindAndGrantedToAndStatus(anyLong(), anyString(), anyString(), anyString()))
        .thenReturn(List.of());
    dataset(LEFT_DATASET, "players");
    dataset(RIGHT_DATASET, "rewards");
    binding(LEFT_BINDING, LEFT_DATASET, LEFT_CONNECTION, "player");
    binding(RIGHT_BINDING, RIGHT_DATASET, RIGHT_CONNECTION, "reward");
    route(LEFT_ROUTE, LEFT_DATASET, LEFT_BINDING);
    route(RIGHT_ROUTE, RIGHT_DATASET, RIGHT_BINDING);
    connection(LEFT_CONNECTION);
    connection(RIGHT_CONNECTION);
    grantRows.put(LEFT_DATASET, grants(LEFT_DATASET, "owner", "reader"));
    grantRows.put(RIGHT_DATASET, grants(RIGHT_DATASET, "owner", "reader"));
    when(datasetGrants.findByTenantIdAndDatasetId(anyLong(), anyLong()))
        .thenAnswer(call -> grantRows.getOrDefault(call.getArgument(1), List.of()));
    leftRow = question(LEFT_QUESTION, LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION);
    rightRow = question(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, RIGHT_CONNECTION);
    when(questions.findByTenantIdAndId(anyLong(), anyLong())).thenAnswer(call -> {
      questionLookups.incrementAndGet();
      DatasetQuestion row = questionRows.get(call.getArgument(1));
      if (row == null || row.getTenantId() != ((Long) call.getArgument(0)).longValue()) return Optional.empty();
      QUESTION_READS.add(row.getId());
      return Optional.of(row);
    });
    when(datasets.findByTenantIdAndId(anyLong(), anyLong())).thenAnswer(call -> {
      Dataset row = datasetRows.get(call.getArgument(1));
      return row == null || row.getTenantId() != ((Long) call.getArgument(0)).longValue()
          ? Optional.empty() : Optional.of(row);
    });
    when(bindings.findByTenantIdAndId(anyLong(), anyLong()))
        .thenAnswer(call -> Optional.ofNullable(bindingRows.get(call.getArgument(1))));
    when(routes.findByTenantIdAndDatasetIdOrderByPriorityAsc(anyLong(), anyLong()))
        .thenAnswer(call -> List.of(routeRows.get(call.getArgument(1))));
  }

  private User user(UserRepository users, long id, String username, String role) {
    User row = new User();
    row.setId(id);
    row.setTenantId(TENANT);
    row.setUsername(username);
    row.setRole(role);
    row.setEnabled(true);
    when(users.findByUsernameAndTenantId(username, TENANT)).thenReturn(Optional.of(row));
    when(users.findById(id)).thenReturn(Optional.of(row));
    return row;
  }

  private TeamMember member(long teamId, long userId, boolean enabled) {
    TeamMember membership = new TeamMember();
    membership.setTenantId(TENANT);
    membership.setTeamId(teamId);
    membership.setUserId(userId);
    membership.setEnabled(enabled);
    return membership;
  }

  private List<DatasetGrant> grants(long dataset, String... subjects) {
    List<DatasetGrant> grants = new ArrayList<>();
    for (String subject : subjects) {
      DatasetGrant grant = new DatasetGrant();
      grant.setTenantId(TENANT);
      grant.setDatasetId(dataset);
      grant.setSubjectType("USER");
      grant.setSubject(subject);
      grant.setScopeJson("{\"selectors\":{}}");
      grants.add(grant);
    }
    return grants;
  }

  private DatasetQuestion question(long id, long dataset, long route, long binding, long connection) {
    DatasetQuestion row = new DatasetQuestion();
    row.setId(id);
    row.setTenantId(TENANT);
    row.setGameId(GAME);
    row.setDatasetId(dataset);
    row.setOwnerId(101L);
    row.setName("Saved " + id);
    row.setVisibility("PROJECT");
    row.setVersion(0L);
    row.setDefinitionJson(json.write(new PreviewRequest(CTX, List.of("player_id", "name"), List.of(), List.of(), 20)));
    row.setStampJson(stampJson(dataset, route, binding, connection));
    questionRows.put(id, row);
    return row;
  }

  private String stampJson(long dataset, long route, long binding, long connection) {
    return json.write(new ExecutionStamp(dataset, route, binding, connection,
        Map.of("dataset", 1L, "route", 1L, "binding", 1L, "connection", 1L)));
  }

  private String bindingJson(long dataset, long connection, String object) {
    return json.write(new BindingForm(dataset, connection, "source-" + dataset, "gamedb", object,
        List.of(new FieldMapping("player_id", "player_id"), new FieldMapping("name", "name")), List.of(), List.of(),
        Distribution.DEDICATED_OBJECT, true, 1L, null));
  }

  private Dataset dataset(long id, String key) {
    Dataset row = new Dataset();
    row.setId(id);
    row.setTenantId(TENANT);
    row.setGameId(GAME);
    row.setKey(key);
    row.setName("Dataset " + id);
    row.setFieldsJson(json.write(FIELDS));
    row.setVersion(1L);
    datasetRows.put(id, row);
    return row;
  }

  private DatasetBinding binding(long id, long dataset, long connection, String object) {
    DatasetBinding row = new DatasetBinding();
    row.setId(id);
    row.setTenantId(TENANT);
    row.setDatasetId(dataset);
    row.setDataSourceId(connection);
    row.setName("source-" + dataset);
    row.setDefinitionJson(bindingJson(dataset, connection, object));
    row.setEnabled(true);
    row.setVersion(1L);
    bindingRows.put(id, row);
    return row;
  }

  private DatasetRoute route(long id, long dataset, long binding) {
    DatasetRoute row = new DatasetRoute();
    row.setId(id);
    row.setTenantId(TENANT);
    row.setDatasetId(dataset);
    row.setBindingId(binding);
    row.setName("route-" + dataset);
    row.setScopeJson("{\"selectors\":{}}");
    row.setPriority(0);
    row.setEnabled(true);
    row.setVersion(1L);
    routeRows.put(dataset, row);
    return row;
  }

  private DataSource connection(long id) {
    DataSource row = connectionRows.get(id);
    if (row == null) {
      row = new DataSource();
      row.setId(id);
      row.setTenantId(TENANT);
      row.setName("source-" + id);
      row.setSourceType("MANAGED");
      row.setDatabaseType(ConnectorType.MYSQL.name());
      row.setEnabled(true);
      row.setConfigVersion(1L);
      connectionRows.put(id, row);
      connectionTypes.put(id, ConnectorType.MYSQL);
    }
    return row;
  }

  private ConnectionSettings settings(DataSource source) {
    return new ConnectionSettings(connectionTypes.getOrDefault(source.getId(), ConnectorType.MYSQL), "localhost", 3306,
        "gamedb", "reader", null, false, false, null, 10);
  }

  private void fieldPolicy(String resource, String field, String viewPermission, String searchPermission,
      boolean masked) {
    FieldPolicy policy = new FieldPolicy();
    policy.setTenantId(TENANT);
    policy.setResourceKind(resource);
    policy.setFieldName(field);
    policy.setViewPermission(viewPermission);
    policy.setSearchPermission(searchPermission);
    policy.setMasked(masked);
    fieldPolicies.put(resource + ":" + field, policy);
  }

  private static JoinRequest request() {
    return new JoinRequest(JoinType.INNER, new JoinInputRef(LEFT_QUESTION, 0L, List.of("player_id")),
        new JoinInputRef(RIGHT_QUESTION, 0L, List.of("player_id")), 20);
  }

  private void assertRejected(Code code, Side side) {
    assertThatThrownBy(() -> join.plan(request())).satisfies(thrown -> {
      assertThat(thrown).isInstanceOf(JoinRejection.class);
      JoinRejection rejection = (JoinRejection) thrown;
      assertThat(rejection.code()).isEqualTo(code.code());
      assertThat(rejection.getMessage()).isEqualTo(code.message());
      assertThat(rejection.failedSide()).isEqualTo(side);
      assertThat(rejection.getMessage()).doesNotContain("gamedb", "player", "reward", "Saved", "SELECT");
    });
  }

  private void authenticate(String username) {
    Authentication authentication = new UsernamePasswordAuthenticationToken(username, null,
        Arrays.stream(new String[] {"ROLE_OPERATOR"}).map(SimpleGrantedAuthority::new).toList());
    SecurityContextHolder.getContext().setAuthentication(authentication);
    TenantContext.setActor(username);
  }

  /** The only registered connector fails the test if planning ever tries to reach the data source. */
  private static final class CountingConnector implements DataConnector {
    private final AtomicInteger opens = new AtomicInteger();

    @Override public ConnectorType type() { return ConnectorType.MYSQL; }

    @Override public Capability capability() {
      return new Capability(ConnectorType.MYSQL, "MySQL", true, true, true, true, true, "counting");
    }

    @Override public Session open(ConnectionSettings settings, String password, long tenantId) {
      opens.incrementAndGet();
      throw new AssertionError("join planning must not open a connection");
    }

    int opens() { return opens.get(); }
  }
}
