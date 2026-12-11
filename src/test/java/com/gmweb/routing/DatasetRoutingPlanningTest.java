package com.gmweb.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.jdbc.JdbcConnector;
import com.gmweb.model.DataSource;
import com.gmweb.model.Game;
import com.gmweb.model.User;
import com.gmweb.model.Zone;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.TeamMemberRepository;
import com.gmweb.repo.TeamRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class DatasetRoutingPlanningTest {
  private static final long DATASET = 10L;
  private static final long GAME = 20L;
  private static final long CONNECTION = 30L;
  private static final long BINDING = 40L;
  private static final long TENANT = 50L;
  private static final long ZONE = 60L;
  private static final Context CONTEXT = new Context(null, null, null, ZONE);

  private final DatasetRouteRepository routes = mock(DatasetRouteRepository.class);
  private final DatasetRepository datasets = mock(DatasetRepository.class);
  private final DatasetBindingRepository bindings = mock(DatasetBindingRepository.class);
  private final DatasetGrantRepository grants = mock(DatasetGrantRepository.class);
  private final GameRepository games = mock(GameRepository.class);
  private final ZoneRepository zones = mock(ZoneRepository.class);
  private final UserRepository users = mock(UserRepository.class);
  private final DataConnectionService connections = mock(DataConnectionService.class);
  private final DatasetFieldAccess fields = mock(DatasetFieldAccess.class);
  private final RoutingJson json = new RoutingJson(new ObjectMapper());
  private final AuditService audit = mock(AuditService.class);
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  private final RoutingContextService contexts = new RoutingContextService(games, mock(GameEnvironmentRepository.class),
      zones, mock(ProjectDimensionRepository.class));
  private final DatasetCatalogService catalog = new DatasetCatalogService(datasets, bindings, routes, contexts,
      json, mock(DataAccessService.class), audit, mock(TransactionTemplate.class), events);
  private final DatasetAuthorization authorization = new DatasetAuthorization(grants, catalog, contexts, json,
      mock(AuthorizationService.class), users, mock(TeamRepository.class), mock(TeamMemberRepository.class), audit, events);
  private final DatasetRoutingService routing = new DatasetRoutingService(routes, catalog, contexts, connections,
      json, audit, events);
  private final DatasetQueryPlanner planner = new DatasetQueryPlanner(authorization, catalog, routing, fields,
      new ConnectorCatalog(List.of(new JdbcConnector(ConnectorType.MYSQL))));
  private final PreviewRequest request = new PreviewRequest(CONTEXT, List.of("name"), List.of(), List.of(), 20);
  private final DatasetBinding binding = new DatasetBinding();

  @BeforeEach void configureRoute() {
    TenantContext.set(TENANT);
    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("reader", "", List.of()));
    var game = new Game();
    game.setEnabled(true);
    game.setGameKey("game");
    when(games.findByTenantIdAndId(TENANT, GAME)).thenReturn(Optional.of(game));
    when(zones.findByTenantIdAndId(TENANT, ZONE)).thenReturn(Optional.of(zone("north")));
    var reader = new User();
    reader.setId(70L);
    reader.setUsername("reader");
    reader.setRole("VIEWER");
    reader.setEnabled(true);
    when(users.findByUsernameAndTenantId("reader", TENANT)).thenReturn(Optional.of(reader));
    var zoneScope = new ScopePolicy(Map.of(ScopePolicy.Dimension.ZONE,
        new ScopePolicy.Selector(ScopePolicy.Mode.EXACT, Long.toString(ZONE))));
    var grant = new DatasetGrant();
    grant.setSubjectType("USER");
    grant.setSubject("reader");
    grant.setScopeJson(json.write(zoneScope));
    when(grants.findByTenantIdAndDatasetId(TENANT, DATASET)).thenReturn(List.of(grant));

    var dataset = new Dataset();
    dataset.setId(DATASET);
    dataset.setGameId(GAME);
    dataset.setKey("players");
    dataset.setName("Players");
    dataset.setFieldsJson(json.write(List.of(new Field("name", ValueType.STRING, false))));
    dataset.setVersion(3);
    when(datasets.findByTenantIdAndId(TENANT, DATASET)).thenReturn(Optional.of(dataset));

    var route = new DatasetRoute();
    route.setId(80L);
    route.setDatasetId(DATASET);
    route.setBindingId(BINDING);
    route.setName("North");
    route.setScopeJson(json.write(zoneScope));
    route.setEnabled(true);
    when(routes.findByTenantIdAndDatasetIdOrderByPriorityAsc(TENANT, DATASET)).thenReturn(List.of(route));

    binding.setId(BINDING);
    binding.setDatasetId(DATASET);
    binding.setName("Players");
    binding.setDataSourceId(CONNECTION);
    binding.setEnabled(true);
    binding.setDefinitionJson(json.write(new BindingForm(DATASET, CONNECTION, "Players", "game", "players",
        List.of(new FieldMapping("name", "player_name")), List.of(),
        List.of(new ScopeColumn(ScopeValue.ZONE_NAME, "zone_name")), Distribution.SHARED_OBJECT, true, 0, null)));
    when(bindings.findByTenantIdAndId(TENANT, BINDING)).thenReturn(Optional.of(binding));
  }

  @AfterEach void clearContext() {
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  @Test void eachAuthorizedPlanUsesOneDatasetScopeAndConnectionSnapshot() {
    DataSource original = source(4, true);
    DataSource updated = source(5, true);
    when(connections.require(CONNECTION)).thenReturn(original, updated);
    when(connections.settings(same(original))).thenReturn(settings(6));
    when(connections.settings(same(updated))).thenReturn(settings(12));
    when(zones.findByTenantIdAndId(TENANT, ZONE))
        .thenReturn(Optional.of(zone("north")), Optional.of(zone("north-renamed")));

    var first = planner.prepare(DATASET, request);
    assertThat(first.summary().stamp().versions()).containsEntry("dataset", 3L).containsEntry("connection", 4L);
    assertThat(first.summary().timeoutSeconds()).isEqualTo(6);
    assertThat(first.resolvedScope()).containsExactly(new Filter("zone_name", Operator.EQ, "north"));
    verify(datasets).findByTenantIdAndId(TENANT, DATASET);
    verify(games).findByTenantIdAndId(TENANT, GAME);
    verify(zones).findByTenantIdAndId(TENANT, ZONE);
    verify(connections).require(CONNECTION);

    var second = planner.prepare(DATASET, request);
    assertThat(second.summary().stamp().versions()).containsEntry("connection", 5L);
    assertThat(second.summary().timeoutSeconds()).isEqualTo(12);
    assertThat(second.resolvedScope()).containsExactly(new Filter("zone_name", Operator.EQ, "north-renamed"));
    assertThatThrownBy(() -> first.requireSameRouteAndScope(second)).isInstanceOf(IllegalStateException.class);
    verify(grants, times(2)).findByTenantIdAndDatasetId(TENANT, DATASET);
    verify(datasets, times(2)).findByTenantIdAndId(TENANT, DATASET);
    verify(games, times(2)).findByTenantIdAndId(TENANT, GAME);
    verify(zones, times(2)).findByTenantIdAndId(TENANT, ZONE);
    verify(connections, times(2)).require(CONNECTION);
  }

  @Test void routeInspectionKeepsItsOwnScopedLookupAndDoesNotLoadConnectionSettings() {
    when(connections.require(CONNECTION)).thenReturn(source(4, true), source(5, false));

    var resolution = routing.resolve(DATASET, CONTEXT);
    assertThat(resolution.status()).isEqualTo("RESOLVED");
    assertThat(resolution.versions()).containsEntry("connection", 4L);
    assertThatThrownBy(() -> planner.prepare(DATASET, request)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("连接已禁用");
    verify(datasets, times(2)).findByTenantIdAndId(TENANT, DATASET);
    verify(games, times(2)).findByTenantIdAndId(TENANT, GAME);
    verify(zones, times(2)).findByTenantIdAndId(TENANT, ZONE);
    verify(connections, never()).settings(any());
    verifyNoInteractions(fields);
  }

  @Test void aFreshAttemptWithRevokedGrantStopsBeforeRouteAndConnectionLookup() {
    when(grants.findByTenantIdAndDatasetId(TENANT, DATASET)).thenReturn(List.of());

    assertThatThrownBy(() -> planner.prepare(DATASET, request)).isInstanceOf(AccessDeniedException.class);
    verifyNoInteractions(routes, bindings, connections, fields);
  }

  @Test void aRouteCannotUseAnotherDatasetsBindingInTheSameTenant() {
    binding.setDatasetId(DATASET + 1);

    assertThatThrownBy(() -> planner.prepare(DATASET, request)).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("绑定不存在");
    verifyNoInteractions(connections, fields);
  }

  private static Zone zone(String name) {
    var zone = new Zone();
    zone.setId(ZONE);
    zone.setGameId(GAME);
    zone.setName(name);
    return zone;
  }

  private static DataSource source(long version, boolean enabled) {
    var source = new DataSource();
    source.setConfigVersion(version);
    source.setEnabled(enabled);
    return source;
  }

  private static ConnectionSettings settings(int timeout) {
    return new ConnectionSettings(ConnectorType.MYSQL, "localhost", 3306, "game", "reader", null,
        false, false, null, timeout);
  }
}
