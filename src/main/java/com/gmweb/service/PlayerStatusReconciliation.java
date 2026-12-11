package com.gmweb.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.OperationTask;
import com.gmweb.web.OperationConflictException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiPredicate;
import org.springframework.stereotype.Service;

/** Resolves unknown player changes and item grants using the game adapter's operation ledger. */
@Service
public class PlayerStatusReconciliation {
  private final CommandEngineService commands;
  private final CommandTaskAccess access;
  private final CommandTaskTransitions transitions;
  private final GamePlayerLookup players;
  private final ObjectMapper mapper;

  public PlayerStatusReconciliation(CommandEngineService commands, CommandTaskAccess access,
      CommandTaskTransitions transitions, GamePlayerLookup players, ObjectMapper mapper) {
    this.commands = commands;
    this.access = access;
    this.transitions = transitions;
    this.players = players;
    this.mapper = mapper;
  }

  public OperationTask reconcile(long id, String actor) {
    return reconcile(id, actor, false);
  }

  public OperationTask reconcileItemGrant(long id, String actor) {
    return reconcile(id, actor, true);
  }

  static boolean hasPendingItemGrantReceipt(OperationTask task) {
    return PlayerItemGrantCommand.KIND.equals(task.getExecutorKind()) && waitingForReceipt(task)
        && CommandTaskTransitions.gameReceiptStamp(task) != null;
  }

  private static boolean waitingForReceipt(OperationTask task) {
    return OperationTask.MANUAL_REVIEW.equals(task.getStatus()) && "UNKNOWN".equals(task.getFailureClass());
  }

  private OperationTask reconcile(long id, String actor, boolean itemGrant) {
    OperationTask task = access.require(commands.get(id), "command:approve");
    if (actor.equals(task.getOperatorName()))
      throw new IllegalArgumentException("申请人不能核定自己的远端结果");
    PlayerModerationTarget target = PlayerModerationTarget.forKind(task.getExecutorKind());
    boolean supported = itemGrant ? PlayerItemGrantCommand.KIND.equals(task.getExecutorKind()) : target != null;
    String stamp = CommandTaskTransitions.gameReceiptStamp(task);
    if (!supported || stamp == null || task.getGameId() == null || task.getEnvironmentId() == null)
      throw new OperationConflictException("此任务没有可核对的已确认回执绑定");
    if (!waitingForReceipt(task)) return task;

    var binding = receiptBinding(task, target, stamp);
    var matches = receiptMatcher(task, target);
    Map<String, Object> keys = new LinkedHashMap<>(Map.of("gameId", task.getGameId().toString(),
        "environmentId", task.getEnvironmentId().toString(), "operationId", task.getOperationId()));
    if (itemGrant) keys.put("tenantId", task.getTenantId().toString());
    Map<?, ?> receipt;
    try {
      receipt = binding.read(keys).block(Duration.ofSeconds(6));
    } catch (RuntimeException failure) {
      throw new OperationConflictException("暂时无法查询游戏回执，请重试");
    }
    boolean applied;
    try {
      applied = RemoteCommandExecutor.verifyReceipt(receipt, 1, matches).succeeded() == 1;
    } catch (RemoteOutcomeUnknownException unverified) {
      throw new OperationConflictException("游戏未返回与该任务匹配的最终回执");
    }
    receiptBinding(task, target, stamp);
    return transitions.settlePlayerReceipt(task, applied, actor);
  }

  private DynamicApiExecutionService.PreparedRead receiptBinding(OperationTask task, PlayerModerationTarget target, String stamp) {
    var environment = players.environment(task.getGameId(), task.getEnvironmentId());
    Long bindingId = target == null ? environment.getPlayerItemGrantReceiptBindingId() : target.receiptBinding(environment);
    if (bindingId == null) throw new OperationConflictException("游戏回执绑定已移除");
    DynamicApiExecutionService.PreparedRead binding;
    try {
      binding = target == null ? players.itemGrantReceiptBinding(bindingId) : players.receiptBinding(bindingId);
    } catch (IllegalArgumentException unavailable) {
      throw new OperationConflictException("游戏回执绑定已变更，请核对原游戏记录");
    }
    if (!stamp.equals(binding.stamp()))
      throw new OperationConflictException("游戏回执绑定已变更，请核对原游戏记录");
    return binding;
  }

  private BiPredicate<Map<?, ?>, Integer> receiptMatcher(OperationTask task, PlayerModerationTarget target) {
    try {
      var payload = mapper.readValue(task.getRequestPayload(), new TypeReference<Map<String, Object>>() {});
      if (target == null) {
        var grant = PlayerItemGrantCommand.Request.parse(payload);
        return (reply, succeeded) -> grant.matches(task, reply, succeeded);
      }
      var change = PlayerStatusCommand.Request.parse(payload, target);
      return (reply, succeeded) -> change.matches(task, reply, succeeded);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("任务参数不可用");
    }
  }
}
