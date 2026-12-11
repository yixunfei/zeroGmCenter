package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.gmweb.model.OperationTask;
import com.gmweb.model.Zone;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.CommandDefinitionRepository;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.ModuleApiBindingRepository;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.security.TenantContext;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ServerStatusServiceTest {
  @AfterEach void clear(){TenantContext.clear();}
  private ServerStatusService service(ZoneRepository zones) {
    return service(zones, mock(OperationTaskRepository.class));
  }

  private ServerStatusService service(ZoneRepository zones, OperationTaskRepository tasks) {
    var routes = mock(ServerSourceRoutes.class);
    when(routes.populate(any(Zone.class))).thenAnswer(call -> call.getArgument(0));
    return new ServerStatusService(zones, mock(GameEnvironmentRepository.class), mock(GameRepository.class),
        mock(DataSourceRepository.class), mock(ModuleApiBindingRepository.class), mock(CommandDefinitionRepository.class),
        tasks, mock(AuditService.class), routes, mock(com.gmweb.security.AuthorizationService.class));
  }
  @Test void allowsMaintenanceAndBlocksOpeningWithoutHealthyBinding(){TenantContext.set(1L);ZoneRepository zones=mock(ZoneRepository.class);Zone z=new Zone();z.setId(1L);z.setTenantId(1L);z.setName("s1");z.setStatus("ONLINE");when(zones.lockStatusTarget(1L,1L)).thenReturn(Optional.of(z));when(zones.save(any())).thenAnswer(i->i.getArgument(0));ServerStatusService s=service(zones);assertThat(s.changeStatus(1,"MAINTENANCE","op").getStatus()).isEqualTo("MAINTENANCE");assertThatThrownBy(()->s.changeStatus(1,"ONLINE","op")).hasMessageContaining("Cannot open");}
  @Test void savesTagsAndOrder(){TenantContext.set(1L);ZoneRepository zones=mock(ZoneRepository.class);when(zones.save(any())).thenAnswer(i->i.getArgument(0));ServerStatusService s=service(zones);Zone z=s.save(null,Map.of("name","new","region","EU","tags",java.util.List.of("推荐","活动"),"sortOrder",3),"op");assertThat(z.getTags()).isEqualTo("推荐,活动");assertThat(z.getSortOrder()).isEqualTo(3);}

  @Test void observationsSurviveProbeFailureAndCannotBeOverwrittenByDesiredStatus() {
    TenantContext.set(1L);
    ZoneRepository zones = mock(ZoneRepository.class);
    Zone zone = new Zone();
    zone.setId(1L);
    zone.setName("EU");
    zone.setPrimaryApiBindingId(11L);
    when(zones.findByTenantIdAndId(1L, 1L)).thenReturn(Optional.of(zone));
    when(zones.lockStatusTarget(1L, 1L)).thenReturn(Optional.of(zone));
    when(zones.save(any())).thenAnswer(call -> call.getArgument(0));
    ServerStatusService service = service(zones);
    service.recordProbe(1, 0, new ServerStatusProbe.Result("HEALTHY", "ONLINE", 7, false), "op");
    assertThat(zone.getSyncStatus()).isEqualTo("DRIFTED");
    service.changeStatus(1, "MAINTENANCE", "op");
    service.recordProbe(1, 0, new ServerStatusProbe.Result("UNHEALTHY", null, null, null), "op");
    assertThat(zone.getStatus()).isEqualTo("MAINTENANCE");
    assertThat(zone.getObservedStatus()).isEqualTo("ONLINE");
    assertThat(zone.getObservedOnlineCount()).isEqualTo(7);
    assertThat(zone.getObservedLoginOpen()).isFalse();
    assertThat(zone.getSyncStatus()).isEqualTo("PROBE_FAILED");
    zone.setVersion(1);
    assertThatThrownBy(() -> service.recordProbe(1, 0, new ServerStatusProbe.Result("HEALTHY", "OFFLINE", 0, true), "op"))
        .isInstanceOf(com.gmweb.web.OperationConflictException.class);
    assertThat(zone.getObservedStatus()).isEqualTo("ONLINE");
    assertThat(zone.getObservedLoginOpen()).isFalse();
    service.recordProbe(1, 1, new ServerStatusProbe.Result("HEALTHY", "ONLINE", 7, null), "op");
    assertThat(zone.getObservedLoginOpen()).isNull();
    TenantContext.setGame(2L);
    assertThatThrownBy(() -> service.get(1)).hasMessageContaining("范围");
  }

  @Test void loginObservationIsOptionalAndRequiresABooleanInTheCorrectProbeReceipt() {
    assertThat(ServerStatusProbe.result(Map.of("zoneId", "17", "status", "ONLINE", "loginOpen", false), 17)
        .loginOpen()).isFalse();
    assertThat(ServerStatusProbe.result(Map.of("zoneId", "17", "status", "ONLINE", "loginOpen", true), 17)
        .loginOpen()).isTrue();
    assertThat(ServerStatusProbe.result(Map.of("zoneId", "17", "status", "ONLINE", "loginOpen", "true"), 17)
        .loginOpen()).isNull();
    assertThat(ServerStatusProbe.result(Map.of("zoneId", "18", "status", "ONLINE", "loginOpen", true), 17)).isNull();
  }

  @Test void aLoginProbeCanReleaseAnUnknownReservationWithoutSettlingItsTask() {
    TenantContext.set(1L);
    var zones = mock(ZoneRepository.class);
    var tasks = mock(OperationTaskRepository.class);
    Zone zone = new Zone();
    zone.setId(1L);
    zone.setLoginCommandKey("zone.login");
    zone.setLoginCommandTaskId(17L);
    zone.setObservedLoginOpen(false);
    zone.setStatus("ONLINE");
    when(zones.lockStatusTarget(1L, 1L)).thenReturn(Optional.of(zone));
    var task = new OperationTask();
    task.setStatus(OperationTask.RUNNING);
    task.setWorkerId("worker");
    when(tasks.findByTenantIdAndId(1L, 17L)).thenReturn(Optional.of(task));
    var service = service(zones, tasks);
    service.recordLoginCommand(1, 17, true, ServerStatusService.CommandOutcome.UNKNOWN, "op");
    assertThat(zone.getDesiredLoginOpen()).isNull();
    service.recordProbe(1, 0, new ServerStatusProbe.Result("HEALTHY", "ONLINE", 5, true), "op");
    assertThat(zone.getLoginCommandTaskId()).isEqualTo(17L);
    assertThat(zone.getLoginSyncStatus()).isEqualTo("OUTCOME_UNKNOWN");
    assertThatThrownBy(() -> service.changeStatus(1, "MAINTENANCE", "op")).hasMessageContaining("登录命令");

    task.setWorkerId(null);
    task.setStatus(OperationTask.MANUAL_REVIEW);
    task.setFailureClass("UNKNOWN");
    service.recordProbe(1, 0, new ServerStatusProbe.Result("HEALTHY", "ONLINE", 5, null), "op");
    assertThat(zone.getLoginCommandTaskId()).isEqualTo(17L);
    service.recordProbe(1, 0, new ServerStatusProbe.Result("HEALTHY", "ONLINE", 5, true), "op");
    assertThat(zone.getLoginCommandTaskId()).isNull();
    assertThat(zone.getObservedLoginOpen()).isTrue();
    assertThat(zone.getDesiredLoginOpen()).isNull();
    assertThat(zone.getLoginSyncStatus()).isEqualTo("OBSERVED");
    assertThat(task.getStatus()).isEqualTo(OperationTask.MANUAL_REVIEW);
  }

  @Test void previewsRebindWithoutChangingZoneAndRefusesAStaleSave() {
    TenantContext.set(1L);
    ZoneRepository zones = mock(ZoneRepository.class);
    Zone zone = new Zone();
    zone.setId(1L);
    zone.setVersion(7);
    zone.setPrimaryApiBindingId(11L);
    when(zones.findByTenantIdAndId(1L, 1L)).thenReturn(Optional.of(zone));
    when(zones.lockStatusTarget(1L, 1L)).thenReturn(Optional.of(zone));
    var input = java.util.Collections.<String, Object>singletonMap("primaryApiBindingId", null);
    var service = service(zones);
    var plan = service.bindingPlan(1, input);
    assertThat(plan.version()).isEqualTo(7);
    assertThat(plan.changed()).isTrue();
    assertThat(plan.resetsObservation()).isTrue();
    assertThat(plan.proposed().primaryApiBindingId()).isNull();
    assertThat(zone.getPrimaryApiBindingId()).isEqualTo(11);
    assertThatThrownBy(() -> service.save(1L, Map.of("version", 6), "op"))
        .isInstanceOf(com.gmweb.web.OperationConflictException.class);
    verify(zones, never()).save(any());
  }
}
