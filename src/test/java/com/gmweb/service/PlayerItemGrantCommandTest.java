package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.model.CommandDefinition;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.OperationTask;
import com.gmweb.model.Tenant;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PlayerItemGrantCommandTest {
  private static final String KEY = "fixture.reward";
  private static final String ROLE = "0009007199254740993";
  private static final String ITEM = "0009007199254740999";
  private static final String LOOKUP = "1".repeat(64);
  private static final String CATALOGUE = "2".repeat(64);
  private final GamePlayerLookup players = mock(GamePlayerLookup.class);
  private final GameItemOptions catalogue = mock(GameItemOptions.class);
  private final RemoteCommandExecutor remote = mock(RemoteCommandExecutor.class);
  private final ScopeContextService scopes = mock(ScopeContextService.class);
  private final PlayerItemGrantCommand grant = new PlayerItemGrantCommand(players, catalogue, remote, scopes);
  private final GameEnvironment environment = new GameEnvironment();
  private final CommandDefinition definition = new CommandDefinition();
  private final OperationTask task = new OperationTask();
  private final Map<String, Object> payload = Map.of("characterId", ROLE, "characterRevision", "role-1",
      "environmentVersion", 3, "lookupStamp", LOOKUP, "itemId", ITEM, "itemRevision", "item-1",
      "catalogueStamp", CATALOGUE, "quantity", 5, "reason", "恢复物品");

  @BeforeEach void setup() {
    environment.setTenantId(1L);
    environment.setGameId(4L);
    environment.setId(8L);
    environment.setVersion(3);
    environment.setPlayerItemGrantCommandKey(KEY);
    environment.setPlayerItemGrantMaxQuantity(10);
    definition.setCommandKey(KEY);
    definition.setVersion(1);
    definition.setApprovalRequired(true);
    task.setId(31L);
    task.setTenantId(1L);
    task.setGameId(4L);
    task.setEnvironmentId(8L);
    task.setOperationId("reward-op");
    task.setCommandVersion(1L);
    task.setTotalItems(1);
    task.setLeaseUntil(Instant.now().plusSeconds(60));
    when(scopes.loadTenant(1L)).thenReturn(new Tenant());
    when(players.environment()).thenReturn(environment);
    when(players.canGrantItems(environment)).thenReturn(true);
    var observation = new GamePlayerLookup.ItemGrantObservation(KEY, 1, 3, LOOKUP, "role-1", 10);
    when(players.read(environment, ROLE)).thenReturn(new GamePlayerLookup.CharacterView(
        ROLE, true, "角色", "ONLINE", "ACTIVE", null, null, null, null, observation, null));
    when(catalogue.grantOptions(eq(environment), eq(ITEM), any())).thenReturn(List.of(
        new GameItemOptions.GrantOption(ITEM, "测试物品", "item-1", CATALOGUE)));
  }

  @Test void enforcesQuantityAndEnvironmentBeforeTargetTransport() {
    var tooMany = new HashMap<>(payload);
    tooMany.put("quantity", 11);
    assertThatThrownBy(() -> grant.execute(definition, tooMany, task)).hasMessageContaining("单次物品发放额度");
    assertThatThrownBy(() -> grant.execute(definition, Map.of(), task)).hasMessageContaining("参数无效");
    environment.setVersion(4);
    assertThatThrownBy(() -> grant.execute(definition, payload, task)).hasMessageContaining("配置已变更");
    verify(players, never()).read(any(GameEnvironment.class), anyString());
    verifyNoInteractions(remote, catalogue);
  }

  @Test void rejectsItemRevisionChangesBeforeDispatch() {
    when(catalogue.grantOptions(eq(environment), eq(ITEM), any())).thenReturn(List.of(
        new GameItemOptions.GrantOption(ITEM, "更新后的物品", "item-2", CATALOGUE)));
    assertThatThrownBy(() -> grant.execute(definition, payload, task)).hasMessageContaining("物品或目录配置已变更");
    verifyNoInteractions(remote);
  }

  @Test void requiresAnExactReceiptForTheApprovedQuantityAndIdentity() {
    var reply = new HashMap<>(Map.ofEntries(Map.entry("operationId", "reward-op"), Map.entry("tenantId", 1),
        Map.entry("gameId", 4), Map.entry("environmentId", 8), Map.entry("characterId", ROLE),
        Map.entry("characterRevision", "role-1"), Map.entry("itemId", ITEM), Map.entry("itemRevision", "item-1"),
        Map.entry("quantity", 4), Map.entry("outcome", "APPLIED"), Map.entry("succeeded", 1), Map.entry("failed", 0)));
    when(remote.execute(eq(definition), eq(payload), eq(task), any())).thenAnswer(call ->
        RemoteCommandExecutor.verifyReceipt(reply, 1, call.getArgument(3)));
    assertThat(grant.preview(definition, payload).message()).contains(ROLE, ITEM, "× 5");
    assertThatThrownBy(() -> grant.execute(definition, payload, task)).isInstanceOf(RemoteOutcomeUnknownException.class);
    reply.put("quantity", 5);
    assertThat(grant.execute(definition, payload, task).succeeded()).isEqualTo(1);
  }

  @Test void preventsDispatchWhenTheConfirmedReceiptBindingChanges() {
    environment.setPlayerItemGrantReceiptBindingId(91L);
    var binding = mock(DynamicApiExecutionService.PreparedRead.class);
    when(players.itemGrantReceiptBinding(91L)).thenReturn(binding);
    when(binding.stamp()).thenReturn("updated-receipt");
    task.setItemGrantReceiptStamp("approved-receipt");
    assertThatThrownBy(() -> grant.execute(definition, payload, task)).hasMessageContaining("发放配置已变更");
    verifyNoInteractions(remote);
  }
}
