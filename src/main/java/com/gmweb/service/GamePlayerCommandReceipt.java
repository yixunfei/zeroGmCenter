package com.gmweb.service;

import com.gmweb.model.OperationTask;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GamePlayerCommandReceipt {
  private final CommandEngineService commands;
  private final AuthorizationService authorization;

  public GamePlayerCommandReceipt(CommandEngineService commands, AuthorizationService authorization) {
    this.commands = commands;
    this.authorization = authorization;
  }

  @Transactional(readOnly = true)
  public Receipt find(String key, String actor) {
    if (key == null || key.isBlank() || key.length() > 160) throw new IllegalArgumentException("请输入有效幂等键");
    Long game = TenantContext.gameId();
    Long environment = TenantContext.environmentId();
    if (game == null || environment == null || TenantContext.zoneId() != null)
      throw new IllegalArgumentException("请选择命令所在游戏和环境");
    if (!authorization.hasResourcePermission(SecurityContextHolder.getContext().getAuthentication(), "command:read",
        game, environment, null)) throw new AccessDeniedException("缺少命令所在环境的读取权限");

    return commands.findAcceptedByIdempotencyKey(key)
        .filter(task -> isSinglePlayerCommand(task) && game.equals(task.getGameId())
            && environment.equals(task.getEnvironmentId()) && actor.equals(task.getOperatorName())
            && key.equals(task.getIdempotencyKey()))
        .map(task -> new Receipt(task.getId().toString()))
        .orElse(null);
  }

  private static boolean isSinglePlayerCommand(OperationTask task) {
    return task.getCommandKey() != null && task.getZoneId() == null && task.getItemGrantBatchId() == null
        && (PlayerModerationTarget.forKind(task.getExecutorKind()) != null
            || PlayerItemGrantCommand.KIND.equals(task.getExecutorKind()));
  }

  public record Receipt(String taskId) {}
}
