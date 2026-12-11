package com.gmweb.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gmweb.model.CommandDefinition;
import com.gmweb.model.GameEnvironment;
import com.gmweb.repo.CommandDefinitionRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/** Reads a role by the game's own identifier within one explicitly configured environment. */
@Service
public class GamePlayerLookup {
  private static final Set<String> INPUTS = Set.of("gameId", "environmentId", "characterId");
  private static final Set<String> RECEIPT_INPUTS = Set.of("gameId", "environmentId", "operationId");
  private static final Set<String> ONLINE = Set.of("ONLINE", "OFFLINE", "UNKNOWN");
  private final ScopeContextService scopes;
  private final DynamicApiExecutionService api;
  private final AuthorizationService authorization;
  private final FieldPolicyService policies;
  private final CommandDefinitionRepository commands;

  public GamePlayerLookup(ScopeContextService scopes, DynamicApiExecutionService api, AuthorizationService authorization,
      FieldPolicyService policies, CommandDefinitionRepository commands) {
    this.scopes = scopes;
    this.api = api;
    this.authorization = authorization;
    this.policies = policies;
    this.commands = commands;
  }

  public GameEnvironment environment() {
    Long gameId = TenantContext.gameId();
    Long environmentId = TenantContext.environmentId();
    if (gameId == null || environmentId == null || TenantContext.zoneId() != null)
      throw new IllegalArgumentException("请选择游戏和环境后查询角色");
    return environment(gameId, environmentId);
  }

  GameEnvironment environment(long gameId, long environmentId) {
    GameEnvironment environment = scopes.requireEnvironment(environmentId);
    if (!environment.isEnabled() || !"ACTIVE".equals(environment.getStatus()) || !Long.valueOf(gameId).equals(environment.getGameId())
        || !scopes.requireGame(gameId).isEnabled())
      throw new IllegalArgumentException("游戏环境不可用");
    return environment;
  }

  public boolean available(GameEnvironment environment) {
    requireRead(environment);
    return environment.getPlayerLookupBindingId() != null;
  }

  public CharacterView read(String characterId) {
    GameEnvironment environment = environment();
    return read(environment, characterId);
  }

  CharacterView read(GameEnvironment environment, String characterId) {
    requireRead(environment);
    validateCharacterId(characterId);
    Long binding = environment.getPlayerLookupBindingId();
    if (binding == null) throw new IllegalArgumentException("当前环境尚未配置角色查询");
    var request = api.prepareReadBinding(binding, INPUTS);
    Map<?, ?> response;
    try {
      response = request.read(Map.of("gameId", environment.getGameId().toString(),
          "environmentId", environment.getId().toString(), "characterId", characterId)).block(Duration.ofSeconds(6));
    } catch (RuntimeException failure) {
      throw new OperationConflictException("远端角色查询失败，请重试");
    }
    Instant receivedAt = Instant.now();
    if (response == null || !environment.getGameId().toString().equals(Objects.toString(response.get("gameId"), ""))
        || !environment.getId().toString().equals(Objects.toString(response.get("environmentId"), ""))
        || !characterId.equals(response.get("characterId")) || !(response.get("found") instanceof Boolean found))
      throw new OperationConflictException("远端角色查询回执与请求不匹配");
    GameEnvironment current = environment();
    requireRead(current);
    if (current.getVersion() != environment.getVersion() || !request.stamp().equals(bindingStamp(binding)))
      throw new OperationConflictException("游戏环境配置已变更，请重新查询");
    var receipt = new GamePlayerReadReceipt(GamePlayerReadReceipt.Source.GAME_PROFILE, receivedAt,
        current.getGameId().toString(), current.getId().toString());
    if (!found) return new CharacterView(characterId, false, null, null, null, null, null, null, null, null, receipt);
    return characterView(characterId, response, current, request.stamp(), receipt);
  }

  String bindingStamp(long binding) {
    return api.prepareReadBinding(binding, INPUTS).stamp();
  }

  DynamicApiExecutionService.PreparedRead assetBinding(long binding) {
    return api.preparePlayerAssets(binding);
  }

  void validateItemCatalogueBinding(long binding) {
    api.prepareItemCatalogue(binding);
  }

  DynamicApiExecutionService.PreparedRead receiptBinding(long binding) {
    return api.prepareReadBinding(binding, RECEIPT_INPUTS);
  }

  DynamicApiExecutionService.PreparedRead itemGrantReceiptBinding(long binding) {
    return api.prepareItemGrantReceipt(binding);
  }

  java.util.Optional<CommandDefinition> statusCommand(String key, PlayerModerationTarget target) {
    return publishedApprovalCommand(key, target.kind);
  }

  java.util.Optional<CommandDefinition> publishedApprovalCommand(String key, String kind) {
    return commands.findByTenantIdAndCommandKey(TenantContext.require(), key)
        .filter(command -> kind.equals(command.getExecutorKind())
            && "PUBLISHED".equals(command.getStatus()) && command.isApprovalRequired());
  }

  void requireRead(GameEnvironment environment) {
    requirePermission("players:read", environment);
    if (!policies.directorySearchable("game_players", "characterId"))
      throw new AccessDeniedException("Missing character search permission");
  }

  void requirePermission(String permission, GameEnvironment environment) {
    if (!hasPermission(permission, environment))
      throw new AccessDeniedException("Missing game environment permission");
  }

  boolean hasPermission(String permission, GameEnvironment environment) {
    var actor = SecurityContextHolder.getContext().getAuthentication();
    return authorization.hasResourcePermission(actor, permission, environment.getGameId(), environment.getId(), null);
  }

  static void validateCharacterId(String characterId) {
    if (characterId == null || characterId.isBlank() || characterId.length() > 100
        || characterId.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("请输入有效角色 ID");
  }

  private CharacterView characterView(String id, Map<?, ?> response, GameEnvironment environment, String stamp,
      GamePlayerReadReceipt receipt) {
    if (!(response.get("onlineState") instanceof String online) || !ONLINE.contains(online)
        || !(response.get("name") instanceof String name) || name.isBlank() || name.length() > 100
        || !(response.get("accountState") instanceof String state) || !PlayerModerationTarget.ACCOUNT.states.contains(state))
      throw new OperationConflictException("远端角色回执缺少有效状态");
    String chat = response.get("chatState") instanceof String value && PlayerModerationTarget.CHAT.states.contains(value)
        ? value : null;
    var fields = new ArrayList<>(List.of("name", "onlineState", "accountState"));
    var data = new LinkedHashMap<String, Object>(Map.of("name", name, "onlineState", online, "accountState", state));
    if (chat != null) {
      fields.add("chatState");
      data.put("chatState", chat);
    }
    var visible = policies.directoryProjection("game_players", fields, Map.of()).apply(data);
    String onlineState = (String) visible.get("onlineState");
    String accountState = (String) visible.get("accountState");
    String chatState = (String) visible.get("chatState");
    ModerationObservation moderation = null;
    ModerationObservation chatModeration = null;
    ModerationObservation kickModeration = null;
    String revision = response.get("characterRevision") instanceof String value && validRevision(value) ? value : null;
    String session = response.get("sessionRevision") instanceof String value && validRevision(value) ? value : null;
    boolean statusBound = revision != null && (environment.getPlayerStatusCommandKey() != null || environment.getPlayerChatCommandKey() != null);
    boolean kickBound = session != null && "ONLINE".equals(online) && online.equals(onlineState) && environment.getPlayerKickCommandKey() != null;
    if ((statusBound || kickBound) && canModerate(environment)) {
      if (statusBound) {
        if (state.equals(accountState)) moderation = moderation(PlayerModerationTarget.ACCOUNT, environment, stamp, revision);
        if (chat != null && chat.equals(chatState)) chatModeration = moderation(PlayerModerationTarget.CHAT, environment, stamp, revision);
      }
      if (kickBound) kickModeration = moderation(PlayerModerationTarget.KICK, environment, stamp, session);
    }
    return new CharacterView(id, true, (String) visible.get("name"), onlineState, accountState, moderation, chatState,
        chatModeration, kickModeration, itemGrant(environment, stamp, revision), receipt);
  }

  boolean canGrantItems(GameEnvironment environment) {
    return environment.getPlayerItemGrantCommandKey() != null && environment.getPlayerItemCatalogueBindingId() != null
        && environment.getPlayerItemGrantMaxQuantity() != null && hasPermission("players:write", environment)
        && hasPermission("operations:submit", environment) && hasPermission("module:execute", environment)
        && hasPermission("command:submit", environment) && hasPermission("command:read", environment);
  }

  private ItemGrantObservation itemGrant(GameEnvironment environment, String stamp, String revision) {
    if (revision == null || !canGrantItems(environment)) return null;
    return publishedApprovalCommand(environment.getPlayerItemGrantCommandKey(), PlayerItemGrantCommand.KIND)
        .map(command -> new ItemGrantObservation(command.getCommandKey(), command.getVersion(), environment.getVersion(),
            stamp, revision, environment.getPlayerItemGrantMaxQuantity()))
        .orElse(null);
  }

  private boolean canModerate(GameEnvironment environment) {
    var actor = SecurityContextHolder.getContext().getAuthentication();
    return authorization.hasResourcePermission(actor, "players:write", environment.getGameId(), environment.getId(), null)
        && authorization.hasResourcePermission(actor, "command:submit", environment.getGameId(), environment.getId(), null);
  }

  private ModerationObservation moderation(PlayerModerationTarget target, GameEnvironment environment, String stamp, String revision) {
    String commandKey = target.commandKey(environment);
    if (commandKey == null) return null;
    return statusCommand(commandKey, target)
        .map(command -> new ModerationObservation(command.getCommandKey(), command.getVersion(), environment.getVersion(), stamp,
            target == PlayerModerationTarget.KICK ? null : revision, target == PlayerModerationTarget.KICK ? revision : null))
        .orElse(null);
  }

  static boolean validRevision(String revision) {
    return revision != null && !revision.isBlank() && revision.length() <= 200
        && revision.chars().noneMatch(Character::isISOControl);
  }

  public record CharacterView(String characterId, boolean found, String name, String onlineState, String accountState,
      @JsonInclude(JsonInclude.Include.NON_NULL) ModerationObservation moderation,
      @JsonInclude(JsonInclude.Include.NON_NULL) String chatState,
      @JsonInclude(JsonInclude.Include.NON_NULL) ModerationObservation chatModeration,
      @JsonInclude(JsonInclude.Include.NON_NULL) ModerationObservation kickModeration,
      @JsonInclude(JsonInclude.Include.NON_NULL) ItemGrantObservation itemGrant,
      GamePlayerReadReceipt receipt) {}

  public record ModerationObservation(String commandKey, long commandVersion, long environmentVersion, String lookupStamp,
      @JsonInclude(JsonInclude.Include.NON_NULL) String characterRevision,
      @JsonInclude(JsonInclude.Include.NON_NULL) String sessionRevision) {}

  public record ItemGrantObservation(String commandKey, long commandVersion, long environmentVersion, String lookupStamp,
      String characterRevision, int maxQuantity) {}
}
