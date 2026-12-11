package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.OperationTask;
import com.gmweb.web.OperationConflictException;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class PlayerItemGrantReconciliationTest {
  private final CommandEngineService commands = mock(CommandEngineService.class);
  private final CommandTaskAccess access = mock(CommandTaskAccess.class);
  private final CommandTaskTransitions transitions = mock(CommandTaskTransitions.class);
  private final GamePlayerLookup players = mock(GamePlayerLookup.class);
  private final ObjectMapper mapper = new ObjectMapper();
  private final PlayerStatusReconciliation reconciliation =
      new PlayerStatusReconciliation(commands, access, transitions, players, mapper);
  private final OperationTask task = new OperationTask();
  private final DynamicApiExecutionService.PreparedRead binding = mock(DynamicApiExecutionService.PreparedRead.class);
  private final Map<String, Object> keys =
      Map.of("tenantId", "1", "gameId", "4", "environmentId", "8", "operationId", "grant-op");

  @BeforeEach void setup() throws Exception {
    task.setId(31L);
    task.setTenantId(1L);
    task.setGameId(4L);
    task.setEnvironmentId(8L);
    task.setOperatorName("submitter");
    task.setOperationId("grant-op");
    task.setExecutorKind(PlayerItemGrantCommand.KIND);
    task.setStatus(OperationTask.MANUAL_REVIEW);
    task.setFailureClass("UNKNOWN");
    task.setItemGrantReceiptStamp("receipt-stamp");
    task.setRequestPayload(mapper.writeValueAsString(Map.of("characterId", "00042", "characterRevision", "role-1",
        "environmentVersion", 7, "lookupStamp", "a".repeat(64), "itemId", "000001", "itemRevision", "item-1",
        "catalogueStamp", "b".repeat(64), "quantity", 6, "reason", "restore")));
    var environment = new GameEnvironment();
    environment.setPlayerItemGrantReceiptBindingId(11L);
    when(commands.get(31)).thenReturn(task);
    when(access.require(task, "command:approve")).thenReturn(task);
    when(players.environment(4L, 8L)).thenReturn(environment);
    when(players.itemGrantReceiptBinding(11L)).thenReturn(binding);
    when(binding.stamp()).thenReturn("receipt-stamp");
  }

  @Test void requiresTheApproverAndTheOriginalReceiptCapabilityBeforeReading() {
    assertThatThrownBy(() -> reconciliation.reconcileItemGrant(31, "submitter")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> reconciliation.reconcile(31, "reviewer")).isInstanceOf(OperationConflictException.class);
    task.setItemGrantReceiptStamp(null);
    assertThatThrownBy(() -> reconciliation.reconcileItemGrant(31, "reviewer")).isInstanceOf(OperationConflictException.class);
    verifyNoInteractions(players, binding, transitions);
  }

  @Test void usesTheVerifiedQuantityAndOriginalOperationForSettlement() {
    Map<String, Object> result = receipt();
    result.put("quantity", 7);
    when(binding.read(keys)).thenReturn(Mono.just(result));
    assertThatThrownBy(() -> reconciliation.reconcileItemGrant(31, "reviewer")).isInstanceOf(OperationConflictException.class);
    verifyNoInteractions(transitions);

    result.put("quantity", 6);
    when(transitions.settlePlayerReceipt(task, true, "reviewer")).thenReturn(task);
    assertThat(reconciliation.reconcileItemGrant(31, "reviewer")).isSameAs(task);
    verify(transitions).settlePlayerReceipt(task, true, "reviewer");
  }

  @Test void refusesAValidReceiptFromAChangedBindingBeforeSettlement() {
    when(binding.read(keys)).thenReturn(Mono.just(receipt()));
    var changed = mock(DynamicApiExecutionService.PreparedRead.class);
    when(changed.stamp()).thenReturn("replacement");
    when(players.itemGrantReceiptBinding(11L)).thenReturn(binding, changed);
    assertThatThrownBy(() -> reconciliation.reconcileItemGrant(31, "reviewer"))
        .isInstanceOf(OperationConflictException.class).hasMessageContaining("绑定已变更");
    verifyNoInteractions(transitions);
  }

  private static Map<String, Object> receipt() {
    return new HashMap<>(Map.ofEntries(Map.entry("operationId", "grant-op"), Map.entry("tenantId", 1),
        Map.entry("gameId", 4), Map.entry("environmentId", 8), Map.entry("characterId", "00042"),
        Map.entry("characterRevision", "role-1"), Map.entry("itemId", "000001"), Map.entry("itemRevision", "item-1"),
        Map.entry("quantity", 6), Map.entry("outcome", "APPLIED"), Map.entry("succeeded", 1), Map.entry("failed", 0)));
  }
}
