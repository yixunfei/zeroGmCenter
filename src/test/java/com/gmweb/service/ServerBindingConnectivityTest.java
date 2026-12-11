package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.gmweb.model.Zone;
import com.gmweb.security.AuthorizationService;
import com.gmweb.web.OperationConflictException;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

class ServerBindingConnectivityTest {
  private final ServerStatusService servers = mock(ServerStatusService.class);
  private final DataSourceExecutionService sources = mock(DataSourceExecutionService.class);
  private final DynamicApiExecutionService apis = mock(DynamicApiExecutionService.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final AuditService audit = mock(AuditService.class);
  private final Authentication actor = mock(Authentication.class);
  private final ServerBindingConnectivity service = new ServerBindingConnectivity(servers, sources, apis, authorization, audit);
  private final Map<String, Object> bindings = Map.of("primaryDataSourceId", 11, "primaryApiBindingId", 12);

  @BeforeEach
  void scope() {
    var zone = new Zone();
    zone.setId(2L);
    zone.setGameId(3L);
    zone.setEnvironmentId(4L);
    zone.setVersion(5);
    when(servers.get(2)).thenReturn(zone);
    when(authorization.hasResourcePermission(actor, "config:write", 3L, 4L, 2L)).thenReturn(true);
    when(authorization.hasResourcePermission(actor, "datasource:execute", 3L, 4L, 2L)).thenReturn(true);
    when(actor.getName()).thenReturn("operator");
    when(servers.bindingPlan(2, bindings)).thenReturn(new ServerStatusService.BindingPlan(5,
        new ServerStatusService.Bindings(null, 13L, 14L, null),
        new ServerStatusService.Bindings(11L, 13L, 12L, null), true, true));
  }

  @Test
  void refusesStaleAndUnauthorizedRequestsBeforeOpeningAnyConnection() {
    assertThatThrownBy(() -> service.check(2, new ServerBindingConnectivity.Request(4L, bindings), actor))
        .isInstanceOf(OperationConflictException.class);
    when(authorization.hasResourcePermission(actor, "datasource:execute", 3L, 4L, 2L)).thenReturn(false);
    assertThatThrownBy(() -> service.check(2, new ServerBindingConnectivity.Request(5L, bindings), actor))
        .isInstanceOf(AccessDeniedException.class);
    verifyNoInteractions(sources, apis, audit);
  }

  @Test
  void reportsOnlyChangedTargetsAndRejectsAReplyForAnotherZone() {
    when(sources.probeServerBinding(11)).thenReturn(true);
    var read = probe("current");
    when(apis.prepareZoneProbe(12)).thenReturn(read);
    var result = service.check(2, new ServerBindingConnectivity.Request(5L, bindings), actor);
    assertThat(result.version()).isEqualTo(5);
    assertThat(result.checks()).containsExactly(new ServerBindingConnectivity.Check("primaryDataSourceId", true),
        new ServerBindingConnectivity.Check("primaryApiBindingId", false));
    verify(sources).probeServerBinding(11);
    verifyNoMoreInteractions(sources);
    verify(read).read(Map.of("zoneId", "2"));
  }

  @Test
  void discardsConnectivityWhenTheProposedApiChangesDuringTheRead() {
    var initial = probe("initial");
    var changed = probe("changed");
    when(apis.prepareZoneProbe(12)).thenReturn(initial, changed);
    assertThatThrownBy(() -> service.check(2, new ServerBindingConnectivity.Request(5L, bindings), actor))
        .isInstanceOf(OperationConflictException.class);
    verifyNoInteractions(audit);
  }

  private static DynamicApiExecutionService.PreparedRead probe(String stamp) {
    var read = mock(DynamicApiExecutionService.PreparedRead.class);
    when(read.stamp()).thenReturn(stamp);
    when(read.read(Map.of("zoneId", "2"))).thenReturn(Mono.just(Map.of("zoneId", 7, "status", "OFFLINE")));
    return read;
  }
}
