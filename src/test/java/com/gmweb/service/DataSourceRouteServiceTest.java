package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.gmweb.model.DataSource;
import com.gmweb.model.DataSourceRoute;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.DataSourceRouteRepository;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.security.TenantContext;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class DataSourceRouteServiceTest {
  @AfterEach void clear() { TenantContext.clear(); }

  @Test
  void resolvesMostSpecificEnabledRouteForCurrentScope() {
    TenantContext.set(1L); TenantContext.setGame(7L); TenantContext.setEnvironment(8L); TenantContext.setZone(9L);
    DataSourceRouteRepository routes = mock(DataSourceRouteRepository.class);
    DataSourceRepository sources = mock(DataSourceRepository.class);
    GameRepository games = mock(GameRepository.class);
    GameEnvironmentRepository environments = mock(GameEnvironmentRepository.class);
    ZoneRepository zones = mock(ZoneRepository.class);
    DataSource source = new DataSource(); source.setId(10L); source.setTenantId(1L); source.setSourceType("SQL_READONLY"); source.setDatabaseType("MYSQL"); source.setEnabled(true);
    when(routes.findByTenantIdAndPurposeOrderByPriorityAsc(1L, "PLAYER_READ")).thenReturn(List.of(
        route(1L, 10L, 7L, 8L, null, "PRIMARY", 1), route(2L, 10L, 7L, 8L, 9L, "BACKUP", 9)));
    when(sources.findByTenantIdAndId(1L, 10L)).thenReturn(Optional.of(source));
    DataSourceRouteService service = new DataSourceRouteService(routes, sources, games, environments, zones,
        new DataSourceConnectorRegistry(new JdbcDialectRegistry()), mock(DataSourceExecutionService.class), mock(AuditService.class));
    assertThat(service.resolve("PLAYER_READ")).isPresent().containsInstanceOf(DataSourceRoute.class);
    assertThat(service.resolve("PLAYER_READ").orElseThrow().getId()).isEqualTo(2L);
  }

  private static DataSourceRoute route(long id, long source, Long game, Long environment, Long zone, String role, int priority) {
    DataSourceRoute route = new DataSourceRoute(); route.setId(id); route.setDataSourceId(source); route.setGameId(game); route.setEnvironmentId(environment); route.setZoneId(zone); route.setPurpose("PLAYER_READ"); route.setRole(role); route.setPriority(priority); route.setEnabled(true); return route;
  }
}
