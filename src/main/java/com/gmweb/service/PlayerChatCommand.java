package com.gmweb.service;

import com.gmweb.model.CommandDefinition;
import com.gmweb.model.OperationTask;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
class PlayerChatCommand implements OperationExecutor {
  static final String KIND = "PLAYER_CHAT";
  private final PlayerStatusCommand common;

  PlayerChatCommand(PlayerStatusCommand common) { this.common = common; }

  @Override
  public String kind() { return KIND; }

  @Override
  public ExecutionResult execute(CommandDefinition definition, Map<String, Object> input, OperationTask task) {
    return common.executeModeration(PlayerModerationTarget.CHAT, definition, input, task);
  }
}
