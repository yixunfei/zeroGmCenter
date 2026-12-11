package com.gmweb.service;

import com.gmweb.model.CommandDefinition;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.OperationTask;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Sends a conditional account-state change for one observed role in one game environment. */
@Component
public class PlayerStatusCommand implements OperationExecutor {
  static final String KIND = "PLAYER_STATUS";
  private static final Set<String> FIELDS = Set.of("characterId", "lookupStamp",
      "environmentVersion", "expectedState", "status", "reason");
  private final GamePlayerLookup players;
  private final RemoteCommandExecutor remote;
  private final ScopeContextService scopes;

  public PlayerStatusCommand(GamePlayerLookup players, RemoteCommandExecutor remote, ScopeContextService scopes) {
    this.players = players;
    this.remote = remote;
    this.scopes = scopes;
  }

  @Override
  public String kind() {
    return KIND;
  }

  static Map<String, Object> inputSchema(PlayerModerationTarget target) {
    var required = new ArrayList<>(FIELDS);
    required.add(target.revisionField);
    required.sort(String::compareTo);
    return Map.of("type", "object", "required", required, "additionalProperties", false,
        "properties", Map.of(
            "characterId", Map.of("type", "string", "minLength", 1, "maxLength", 100),
            target.revisionField, Map.of("type", "string", "minLength", 1, "maxLength", 200),
            "lookupStamp", Map.of("type", "string", "pattern", "^[a-f0-9]{64}$"),
            "environmentVersion", Map.of("type", "integer", "minimum", 0),
            "expectedState", Map.of("type", "string", "enum", target.expectedStates()),
            "status", Map.of("type", "string", "enum", target.requestedStates()),
            "reason", Map.of("type", "string", "minLength", 1, "maxLength", 500)));
  }

  Preview preview(CommandDefinition definition, Map<String, Object> payload) {
    PlayerModerationTarget target = PlayerModerationTarget.forKind(definition.getExecutorKind());
    if (target == null) throw new IllegalArgumentException("角色状态命令类型无效");
    Request request = Request.parse(payload, target);
    GameEnvironment environment = validateTarget(definition, request);
    return new Preview("角色 " + request.characterId() + " 的" + target.label + "将从 " + request.expectedState()
        + " 变更为 " + request.status(), receiptStamp(target, environment));
  }

  @Override
  public ExecutionResult execute(CommandDefinition definition, Map<String, Object> payload, OperationTask task) {
    return executeModeration(PlayerModerationTarget.ACCOUNT, definition, payload, task);
  }

  ExecutionResult executeModeration(PlayerModerationTarget target, CommandDefinition definition,
      Map<String, Object> payload, OperationTask task) {
    if (task.getCommandVersion() == null || task.getGameId() == null || task.getEnvironmentId() == null
        || task.getZoneId() != null || task.getTotalItems() != 1 || !definition.isApprovalRequired())
      throw new IllegalArgumentException("角色状态命令缺少有效的审批目标");
    Request request = Request.parse(payload, target);
    try {
      GameEnvironment environment = validateTarget(definition, request);
      if (!Objects.equals(task.getPlayerStatusReceiptStamp(), receiptStamp(target, environment)))
        throw new IllegalArgumentException("角色操作回执配置已变更，请重新申请");
    } catch (OperationConflictException changed) {
      throw new IllegalArgumentException(changed.getMessage());
    }
    if (!scopes.loadTenant(TenantContext.require()).acceptsWrites())
      throw new IllegalArgumentException("租户已暂停写入，请核对后重新提交");
    if (task.getLeaseUntil() == null || !task.getLeaseUntil().isAfter(Instant.now()))
      throw new RemoteOutcomeUnknownException("角色状态命令领取已过期，请查阅任务");
    return remote.execute(definition, payload, task, (reply, succeeded) -> request.matches(task, reply, succeeded));
  }

  private GameEnvironment validateTarget(CommandDefinition definition, Request request) {
    GameEnvironment environment = players.environment();
    players.requirePermission("players:write", environment);
    players.requirePermission("command:submit", environment);
    PlayerModerationTarget target = request.target();
    if (!definition.getCommandKey().equals(target.commandKey(environment))
        || environment.getVersion() != request.environmentVersion())
      throw new OperationConflictException("角色状态命令或环境配置已变更，请重新查询角色");
    var observation = players.read(environment, request.characterId());
    var moderation = switch (target) {
      case ACCOUNT -> observation.moderation();
      case CHAT -> observation.chatModeration();
      case KICK -> observation.kickModeration();
    };
    String state = switch (target) {
      case ACCOUNT -> observation.accountState();
      case CHAT -> observation.chatState();
      case KICK -> observation.onlineState();
    };
    if (!observation.found() || !request.expectedState().equals(state) || moderation == null
        || definition.getVersion() != moderation.commandVersion()
        || !request.revision().equals(target == PlayerModerationTarget.KICK ? moderation.sessionRevision() : moderation.characterRevision())
        || !request.lookupStamp().equals(moderation.lookupStamp()))
      throw new OperationConflictException("远端角色状态已变更，请重新查询角色");
    return environment;
  }

  private String receiptStamp(PlayerModerationTarget target, GameEnvironment environment) {
    Long binding = target.receiptBinding(environment);
    return binding == null ? null : players.receiptBinding(binding).stamp();
  }

  record Preview(String message, String receiptStamp) {}

  record Request(PlayerModerationTarget target, String characterId, String revision, String lookupStamp, long environmentVersion,
      String expectedState, String status) {
    static Request parse(Map<String, Object> values, PlayerModerationTarget target) {
      if (values.size() != FIELDS.size() + 1 || !values.keySet().containsAll(FIELDS)
          || !(values.get("characterId") instanceof String id) || id.isBlank() || id.length() > 100
          || !(values.get(target.revisionField) instanceof String revision) || !GamePlayerLookup.validRevision(revision)
          || !(values.get("lookupStamp") instanceof String stamp) || !stamp.matches("[a-f0-9]{64}")
          || !(values.get("expectedState") instanceof String before) || !target.expectedStates().contains(before)
          || !(values.get("status") instanceof String after) || !target.requestedStates().contains(after)
          || before.equals(after) || !(values.get("reason") instanceof String reason) || reason.isBlank() || reason.length() > 500)
        throw new IllegalArgumentException("角色状态变更参数无效");
      try {
        long version = new java.math.BigDecimal(Objects.toString(values.get("environmentVersion"), "")).longValueExact();
        if (version < 0) throw new NumberFormatException();
        return new Request(target, id, revision, stamp, version, before, after);
      } catch (ArithmeticException | NumberFormatException invalid) {
        throw new IllegalArgumentException("角色环境版本无效");
      }
    }

    boolean matches(OperationTask task, Map<?, ?> reply, int succeeded) {
      if (!task.getOperationId().equals(reply.get("operationId")) || !characterId.equals(reply.get("characterId"))
          || !task.getGameId().toString().equals(Objects.toString(reply.get("gameId"), ""))
          || !task.getEnvironmentId().toString().equals(Objects.toString(reply.get("environmentId"), ""))) return false;
      if (succeeded == 0) return "REJECTED".equals(reply.get("outcome"));
      return "APPLIED".equals(reply.get("outcome")) && status.equals(reply.get(target.stateField))
          && revision.equals(reply.get("previousRevision"))
          && reply.get(target.revisionField) instanceof String nextRevision && GamePlayerLookup.validRevision(nextRevision)
          && !revision.equals(nextRevision);
    }
  }
}
