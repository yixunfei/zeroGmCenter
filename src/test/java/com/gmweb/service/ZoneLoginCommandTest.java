package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.model.CommandDefinition;
import com.gmweb.model.OperationTask;
import com.gmweb.model.Tenant;
import com.gmweb.model.Zone;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ZoneLoginCommandTest {
  private final ServerStatusService servers = mock(ServerStatusService.class);
  private final ServerStatusProbe probe = mock(ServerStatusProbe.class);
  private final RemoteCommandExecutor remote = mock(RemoteCommandExecutor.class);
  private final ScopeContextService scopes = mock(ScopeContextService.class);
  private final ZoneLoginCommand executor = new ZoneLoginCommand(servers, probe, remote, scopes, mock(CommandTaskAccess.class));
  private final Map<String, Object> payload =
      Map.of("zoneId", 31L, "zoneVersion", 1, "expectedLoginOpen", true, "loginOpen", false, "reason", "restore");

  @Test void doesNotReserveOrDispatchAfterGameStateChanges() {
    CommandDefinition definition = definition();
    OperationTask task = task();
    Zone zone = target();
    when(scopes.loadTenant(11L)).thenReturn(new Tenant());
    doThrow(new OperationConflictException("login changed")).when(probe).requireCurrentLogin(eq(zone), eq(true), any());

    assertThatThrownBy(() -> executor.execute(definition, payload, task))
        .isInstanceOf(IllegalArgumentException.class).hasMessage("login changed");
    verify(servers, never()).reserveLoginCommand(anyString(), anyMap(), anyLong(), anyString());
    verifyNoInteractions(remote);
  }

  @Test void recordsTheRequestedStateOnlyAfterTheMatchedReceipt() {
    var definition = definition();
    var task = task();
    var zone = target();
    var receipt = receipt();
    when(scopes.loadTenant(11L)).thenReturn(new Tenant());
    when(remote.execute(eq(definition), eq(payload), eq(task), any())).thenAnswer(call ->
        RemoteCommandExecutor.verifyReceipt(receipt, 1, call.getArgument(3)));

    assertThat(executor.execute(definition, payload, task).succeeded()).isEqualTo(1);
    var order = inOrder(probe, servers, remote);
    order.verify(probe).requireCurrentLogin(eq(zone), eq(true), any());
    order.verify(servers).reserveLoginCommand("zone.login", payload, 19L, "operator");
    order.verify(remote).execute(eq(definition), eq(payload), eq(task), any());
    order.verify(servers).recordLoginCommand(31L, 19L, false, ServerStatusService.CommandOutcome.ACCEPTED, "operator");
  }

  @Test void mismatchedDestinationAndLoginStateAreIndeterminate() {
    var definition = definition();
    var task = task();
    target();
    var receipt = receipt();
    when(scopes.loadTenant(11L)).thenReturn(new Tenant());
    when(remote.execute(eq(definition), eq(payload), eq(task), any())).thenAnswer(call ->
        RemoteCommandExecutor.verifyReceipt(receipt, 1, call.getArgument(3)));
    receipt.put("environmentId", 99L);
    assertThatThrownBy(() -> executor.execute(definition, payload, task)).isInstanceOf(RemoteOutcomeUnknownException.class);
    verify(servers).recordLoginCommand(31L, 19L, false, ServerStatusService.CommandOutcome.UNKNOWN, "operator");
    receipt.put("environmentId", 21L);
    receipt.put("loginOpen", "false");
    assertThat(ZoneLoginCommand.matches(task, false, receipt, 1)).isFalse();
  }

  private Zone target() {
    var zone = new Zone();
    zone.setId(31L);
    zone.setGameId(14L);
    zone.setEnvironmentId(21L);
    when(servers.loginTarget("zone.login", payload)).thenReturn(zone);
    return zone;
  }

  private static CommandDefinition definition() {
    var definition = new CommandDefinition();
    definition.setCommandKey("zone.login");
    definition.setApprovalRequired(true);
    return definition;
  }

  private static OperationTask task() {
    var task = new OperationTask();
    task.setId(19L);
    task.setTenantId(11L);
    task.setZoneId(31L);
    task.setGameId(14L);
    task.setEnvironmentId(21L);
    task.setCommandVersion(2L);
    task.setOperatorName("operator");
    task.setOperationId("cmd-test");
    task.setTotalItems(1);
    task.setLeaseUntil(Instant.now().plusSeconds(30));
    return task;
  }

  private static Map<String, Object> receipt() {
    return new LinkedHashMap<>(Map.of("succeeded", 1, "failed", 0, "outcome", "APPLIED", "operationId", "cmd-test",
        "tenantId", 11L, "gameId", 14L, "environmentId", "21", "zoneId", 31L, "previousLoginOpen", true, "loginOpen", false));
  }
}
