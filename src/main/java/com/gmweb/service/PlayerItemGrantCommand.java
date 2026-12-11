package com.gmweb.service;

import com.gmweb.model.CommandDefinition;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.OperationTask;
import com.gmweb.web.OperationConflictException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** Applies an approved, scoped item grant for one versioned character and catalogue entry. */
@Component
public class PlayerItemGrantCommand implements OperationExecutor {
  static final String KIND = "PLAYER_ITEM_GRANT";
  static final int MAX_QUANTITY = 1_000_000;
  private static final Map<String, Object> STAMP = Map.of("type", "string", "pattern", "^[a-f0-9]{64}$");
  private final GamePlayerLookup players;
  private final GameItemOptions items;
  private final RemoteCommandExecutor remote;
  private final ScopeContextService scopes;

  public PlayerItemGrantCommand(GamePlayerLookup players, GameItemOptions items, RemoteCommandExecutor remote,
      ScopeContextService scopes) {
    this.players = players;
    this.items = items;
    this.remote = remote;
    this.scopes = scopes;
  }

  @Override public String kind() { return KIND; }

  static Map<String, Object> inputSchema() {
    Map<String, Object> properties = Map.of("characterId", string(100), "characterRevision", string(200),
        "environmentVersion", Map.of("type", "integer", "minimum", 0), "lookupStamp", STAMP,
        "itemId", string(200), "itemRevision", string(200), "catalogueStamp", STAMP,
        "quantity", Map.of("type", "integer", "minimum", 1, "maximum", MAX_QUANTITY), "reason", string(500));
    return Map.of("type", "object", "additionalProperties", false,
        "required", properties.keySet().stream().sorted().toList(), "properties", properties);
  }

  private static Map<String, Object> string(int maxLength) {
    return Map.of("type", "string", "minLength", 1, "maxLength", maxLength);
  }

  public List<GameItemOptions.GrantOption> options(String query) {
    GameEnvironment environment = players.environment();
    requireGrant(environment);
    return items.grantOptions(environment, query, SecurityContextHolder.getContext().getAuthentication());
  }

  Preview preview(CommandDefinition definition, Map<String, Object> payload) {
    Request request = Request.parse(payload);
    GameEnvironment environment = players.environment();
    GameItemOptions.GrantOption item = verifyTarget(definition, request, environment);
    return new Preview("角色 " + request.characterId() + " 将申请发放 " + item.name()
        + "（" + request.itemId() + "）× " + request.quantity(), receiptStamp(environment));
  }

  @Override
  public ExecutionResult execute(CommandDefinition definition, Map<String, Object> payload, OperationTask task) {
    if (task.getCommandVersion() == null || task.getTenantId() == null || task.getGameId() == null
        || task.getEnvironmentId() == null || task.getZoneId() != null || task.getTotalItems() != 1
        || !definition.isApprovalRequired())
      throw new IllegalArgumentException("物品发放任务缺少有效的审批目标");
    requireDispatch(task);
    Request request = Request.parse(payload);
    GameEnvironment environment = players.environment();
    if (!Objects.equals(task.getEnvironmentId(), environment.getId()) || !Objects.equals(task.getGameId(), environment.getGameId()))
      throw new IllegalArgumentException("物品发放目标与审批记录不一致");
    try {
      verifyTarget(definition, request, environment);
    } catch (OperationConflictException changed) {
      throw new IllegalArgumentException(changed.getMessage());
    }
    requireDispatch(task);
    GameEnvironment current = players.environment();
    requireGrant(current);
    if (current.getVersion() != environment.getVersion() || !Objects.equals(task.getItemGrantReceiptStamp(), receiptStamp(current)))
      throw new IllegalArgumentException("物品发放配置已变更，请重新申请");
    return remote.execute(definition, payload, task, (receipt, succeeded) -> request.matches(task, receipt, succeeded));
  }

  private GameItemOptions.GrantOption verifyTarget(CommandDefinition definition, Request request, GameEnvironment environment) {
    requireGrant(environment);
    if (!definition.getCommandKey().equals(environment.getPlayerItemGrantCommandKey())
        || environment.getVersion() != request.environmentVersion())
      throw new OperationConflictException("物品发放配置已变更，请重新查询角色");
    if (request.quantity() > environment.getPlayerItemGrantMaxQuantity())
      throw new IllegalArgumentException("数量超过此环境的单次物品发放额度");
    var character = players.read(environment, request.characterId());
    var observation = character.itemGrant();
    if (!character.found() || observation == null || definition.getVersion() != observation.commandVersion()
        || !request.lookupStamp().equals(observation.lookupStamp()) || !request.characterRevision().equals(observation.characterRevision()))
      throw new OperationConflictException("角色或角色查询配置已变更，请重新查询角色");
    return items.grantOptions(environment, request.itemId(), SecurityContextHolder.getContext().getAuthentication()).stream()
        .filter(item -> request.itemId().equals(item.id()) && request.itemRevision().equals(item.itemRevision())
            && request.catalogueStamp().equals(item.catalogueStamp()))
        .findFirst().orElseThrow(() -> new OperationConflictException("物品或目录配置已变更，请重新选择物品"));
  }

  private void requireGrant(GameEnvironment environment) {
    players.requireRead(environment);
    if (!players.canGrantItems(environment))
      throw new AccessDeniedException("当前环境的物品发放能力或权限不可用");
  }

  private void requireDispatch(OperationTask task) {
    if (!scopes.loadTenant(task.getTenantId()).acceptsWrites())
      throw new IllegalArgumentException("租户已暂停写入，请核对后重新申请");
    if (task.getLeaseUntil() == null || !task.getLeaseUntil().isAfter(Instant.now()))
      throw new IllegalArgumentException("物品发放任务执行许可已过期");
  }

  private String receiptStamp(GameEnvironment environment) {
    Long binding = environment.getPlayerItemGrantReceiptBindingId();
    return binding == null ? null : players.itemGrantReceiptBinding(binding).stamp();
  }

  record Preview(String message, String receiptStamp) {}

  record Request(String characterId, String characterRevision, long environmentVersion, String lookupStamp,
      String itemId, String itemRevision, String catalogueStamp, int quantity) {
    static Request parse(Map<String, Object> value) {
      if (value.size() != 9 || !(value.get("characterId") instanceof String characterId)
          || !(value.get("characterRevision") instanceof String characterRevision) || !GamePlayerLookup.validRevision(characterRevision)
          || !(value.get("itemId") instanceof String itemId) || !GamePlayerLookup.validRevision(itemId) || !itemId.equals(itemId.strip())
          || !(value.get("itemRevision") instanceof String itemRevision) || !GamePlayerLookup.validRevision(itemRevision)
          || !(value.get("lookupStamp") instanceof String lookupStamp) || !lookupStamp.matches("[a-f0-9]{64}")
          || !(value.get("catalogueStamp") instanceof String catalogueStamp) || !catalogueStamp.matches("[a-f0-9]{64}")
          || !(value.get("reason") instanceof String reason) || reason.isBlank() || reason.length() > 500
          || !(value.get("environmentVersion") instanceof Number env) || !(value.get("quantity") instanceof Number count))
        throw invalid();
      GamePlayerLookup.validateCharacterId(characterId);
      try {
        long version = new BigDecimal(env.toString()).longValueExact();
        int quantity = new BigDecimal(count.toString()).intValueExact();
        if (version < 0 || quantity < 1 || quantity > MAX_QUANTITY) throw invalid();
        return new Request(characterId, characterRevision, version, lookupStamp, itemId, itemRevision, catalogueStamp, quantity);
      } catch (ArithmeticException | NumberFormatException badNumber) {
        throw invalid();
      }
    }

    boolean matches(OperationTask task, Map<?, ?> receipt, int succeeded) {
      if (!task.getOperationId().equals(receipt.get("operationId"))
          || !task.getTenantId().toString().equals(Objects.toString(receipt.get("tenantId"), ""))
          || !task.getGameId().toString().equals(Objects.toString(receipt.get("gameId"), ""))
          || !task.getEnvironmentId().toString().equals(Objects.toString(receipt.get("environmentId"), ""))
          || !characterId.equals(receipt.get("characterId")) || !characterRevision.equals(receipt.get("characterRevision"))
          || !itemId.equals(receipt.get("itemId")) || !itemRevision.equals(receipt.get("itemRevision"))
          || !Integer.toString(quantity).equals(Objects.toString(receipt.get("quantity"), ""))) return false;
      return (succeeded == 0 ? "REJECTED" : "APPLIED").equals(receipt.get("outcome"));
    }

    private static IllegalArgumentException invalid() {
      return new IllegalArgumentException("物品发放参数无效");
    }
  }
}
