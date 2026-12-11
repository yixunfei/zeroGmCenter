package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.gmweb.model.CommandDefinition;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.OperationTask;
import com.gmweb.model.Tenant;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PlayerStatusCommandTest {
  private static final String KEY = "fixture.player-status";
  private static final String STAMP = "a".repeat(64);
  private final GamePlayerLookup players = mock(GamePlayerLookup.class);
  private final ConnectorEndpointResolver endpoints = mock(ConnectorEndpointResolver.class);
  private final ScopeContextService scopes = mock(ScopeContextService.class);
  private final GameEnvironment environment = new GameEnvironment();
  private final CommandDefinition definition = new CommandDefinition();
  private final OperationTask task = new OperationTask();
  private final PlayerStatusCommand command = new PlayerStatusCommand(players, new RemoteCommandExecutor(endpoints), scopes);
  private final Map<String, Object> payload = Map.of("characterId", "00042", "expectedState", "ACTIVE",
      "status", "BANNED", "characterRevision", "rev-1", "lookupStamp", STAMP, "environmentVersion", 3, "reason", "test");

  @BeforeEach
  void configure() {
    TenantContext.set(1L);
    environment.setVersion(3L);
    environment.setPlayerStatusCommandKey(KEY);
    definition.setCommandKey(KEY);
    definition.setExecutorKind(PlayerStatusCommand.KIND);
    definition.setVersion(1L);
    definition.setApprovalRequired(true);
    task.setCommandVersion(1L);
    task.setId(128L);
    task.setOperationId("operation-128");
    task.setGameId(4L);
    task.setEnvironmentId(8L);
    task.setTotalItems(1);
    task.setIdempotencyKey("player-status");
    task.setLeaseUntil(Instant.now().plusSeconds(120));
    when(players.environment()).thenReturn(environment);
    when(players.read(environment, "00042")).thenReturn(observation("rev-1"));
    when(scopes.loadTenant(1L)).thenReturn(new Tenant());
  }

  @AfterEach
  void clearScope() {
    TenantContext.clear();
  }

  @Test
  void staleObservedRevisionDoesNotDispatch() {
    when(players.read(environment, "00042")).thenReturn(observation("rev-2"));
    assertThatThrownBy(() -> command.execute(definition, payload, task))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("已变更");
    verifyNoInteractions(endpoints);
  }

  @Test
  void anotherOperationsReceiptCannotConfirmThisWrite() {
    var receipt = new HashMap<String, Object>(Map.of("operationId", "operation-128", "gameId", 4,
        "environmentId", 8, "characterId", "00042", "outcome", "APPLIED", "accountState", "BANNED",
        "previousRevision", "rev-1", "characterRevision", "rev-2", "succeeded", 1, "failed", 0));
    when(endpoints.postCommand(any(), any(), eq("player-status"), eq(Map.class))).thenReturn(receipt);
    assertThat(command.execute(definition, payload, task).succeeded()).isEqualTo(1);
    receipt.put("operationId", "other-operation");
    assertThatThrownBy(() -> command.execute(definition, payload, task)).isInstanceOf(RemoteOutcomeUnknownException.class);
  }

  @Test
  void chatCommandsRequireTheObservedChatStateAndConfirmOnlyChatReceipts() {
    String chatKey = "fixture.player-chat";
    environment.setPlayerChatCommandKey(chatKey);
    definition.setCommandKey(chatKey);
    definition.setExecutorKind(PlayerChatCommand.KIND);
    var chat = new PlayerChatCommand(command);
    when(players.read(environment, "00042")).thenReturn(new GamePlayerLookup.CharacterView("00042", true, "角色",
        "OFFLINE", "ACTIVE", null, "UNMUTED", new GamePlayerLookup.ModerationObservation(chatKey, 1, 3, STAMP, "rev-1", null),
        null, null, null));
    var changes = new HashMap<>(payload);
    changes.put("expectedState", "UNMUTED");
    changes.put("status", "MUTED");
    assertThat(command.preview(definition, changes).message()).contains("聊天状态", "UNMUTED", "MUTED");
    assertThatThrownBy(() -> chat.execute(definition, payload, task)).isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(endpoints);

    var receipt = new HashMap<String, Object>(Map.of("operationId", "operation-128", "gameId", 4,
        "environmentId", 8, "characterId", "00042", "outcome", "APPLIED", "accountState", "MUTED",
        "previousRevision", "rev-1", "characterRevision", "rev-2", "succeeded", 1, "failed", 0));
    when(endpoints.postCommand(any(), any(), eq("player-status"), eq(Map.class))).thenReturn(receipt);
    assertThatThrownBy(() -> chat.execute(definition, changes, task)).isInstanceOf(RemoteOutcomeUnknownException.class);
    receipt.put("chatState", "MUTED");
    assertThat(chat.execute(definition, changes, task).succeeded()).isEqualTo(1);
  }

  @Test
  void aKickAppliesOnlyToTheObservedSessionAndCannotMakeAPlayerOnline() {
    String key = "fixture.player-kick";
    environment.setPlayerKickCommandKey(key);
    definition.setCommandKey(key);
    definition.setExecutorKind(PlayerKickCommand.KIND);
    var kick = new PlayerKickCommand(command);
    var oldSession = new HashMap<>(payload);
    oldSession.remove("characterRevision");
    oldSession.put("sessionRevision", "session-1");
    oldSession.put("expectedState", "ONLINE");
    oldSession.put("status", "OFFLINE");
    when(players.read(environment, "00042")).thenReturn(new GamePlayerLookup.CharacterView("00042", true, "角色",
        "ONLINE", "ACTIVE", null, null, null, new GamePlayerLookup.ModerationObservation(key, 1, 3, STAMP, null, "session-2"), null, null));
    assertThatThrownBy(() -> kick.execute(definition, oldSession, task)).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("已变更");
    assertThatThrownBy(() -> kick.execute(definition, payload, task)).isInstanceOf(IllegalArgumentException.class);
    var inverse = new HashMap<>(oldSession);
    inverse.put("status", "ONLINE");
    inverse.put("expectedState", "OFFLINE");
    assertThatThrownBy(() -> kick.execute(definition, inverse, task)).isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(endpoints);

    var currentSession = new HashMap<>(oldSession);
    currentSession.put("sessionRevision", "session-2");
    var receipt = new HashMap<String, Object>(Map.of("operationId", "operation-128", "gameId", 4,
        "environmentId", 8, "characterId", "00042", "outcome", "APPLIED", "onlineState", "OFFLINE",
        "previousRevision", "session-2", "characterRevision", "rev-2", "succeeded", 1, "failed", 0));
    when(endpoints.postCommand(any(), any(), eq("player-status"), eq(Map.class))).thenReturn(receipt);
    assertThatThrownBy(() -> kick.execute(definition, currentSession, task)).isInstanceOf(RemoteOutcomeUnknownException.class);
    receipt.put("sessionRevision", "session-3");
    assertThat(kick.execute(definition, currentSession, task).succeeded()).isEqualTo(1);
  }

  private static GamePlayerLookup.CharacterView observation(String revision) {
    return new GamePlayerLookup.CharacterView("00042", true, "角色", "OFFLINE", "ACTIVE",
        new GamePlayerLookup.ModerationObservation(KEY, 1, 3, STAMP, revision, null), null, null, null, null, null);
  }
}
