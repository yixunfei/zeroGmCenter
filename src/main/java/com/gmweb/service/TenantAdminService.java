package com.gmweb.service;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/**
 * Tenant, game, environment, team and quota administration (roadmap 4.1).
 *
 * <p>Sensitive administration is written as an audited state transition on
 * `tenant_lifecycle_events`, and quota limits are enforced here rather than trusted to
 * the caller.
 */
@Service
public class TenantAdminService {
  public static final List<String> DEFAULT_QUOTA_KEYS =
      List.of("members", "games", "environments", "plugins", "task_concurrency", "export_rows_per_day",
          "api_requests_per_minute", "storage_mb");

  private final TenantRepository tenants;
  private final TenantQuotaRepository quotas;
  private final TenantLifecycleEventRepository lifecycleEvents;
  private final GameRepository games;
  private final GameEnvironmentRepository environments;
  private final TeamRepository teams;
  private final TeamMemberRepository teamMembers;
  private final TenantMemberRepository members;
  private final AuditService audit;
  private final TenantRowLock tenantLock;
  private final GamePlayerLookup gamePlayers;

  public TenantAdminService(TenantRepository tenants, TenantQuotaRepository quotas,
      TenantLifecycleEventRepository lifecycleEvents, GameRepository games, GameEnvironmentRepository environments,
      TeamRepository teams, TeamMemberRepository teamMembers, TenantMemberRepository members, AuditService audit,
      TenantRowLock tenantLock, GamePlayerLookup gamePlayers) {
    this.tenants = tenants;
    this.quotas = quotas;
    this.lifecycleEvents = lifecycleEvents;
    this.games = games;
    this.environments = environments;
    this.teams = teams;
    this.teamMembers = teamMembers;
    this.members = members;
    this.audit = audit;
    this.tenantLock = tenantLock;
    this.gamePlayers = gamePlayers;
  }

  private long tenant() {
    return TenantContext.require();
  }

  // ---------------------------------------------------------------- tenant profile

  public Tenant current() {
    return tenants.findById(tenant()).orElseThrow(() -> new IllegalArgumentException("Tenant does not exist"));
  }

  @Transactional
  public Tenant updateProfile(Map<String, Object> body, String actor) {
    Tenant t = current();
    if (body.containsKey("name")) t.setName(requireText(body.get("name"), 160, "name"));
    if (body.containsKey("timezone")) t.setTimezone(requireText(body.get("timezone"), 64, "timezone"));
    if (body.containsKey("locale")) t.setLocale(requireText(body.get("locale"), 20, "locale"));
    if (body.containsKey("currency")) t.setCurrency(requireText(body.get("currency"), 10, "currency"));
    if (body.containsKey("dataRegion")) t.setDataRegion(requireText(body.get("dataRegion"), 60, "dataRegion"));
    Tenant saved = tenants.save(t);
    audit.record(actor, "TENANT_PROFILE_UPDATED", String.valueOf(saved.getId()), "tenantKey=" + saved.getTenantKey());
    return saved;
  }

  @Transactional
  public Tenant transition(String state, String reason, String actor) {
    String target = Objects.toString(state, "").toUpperCase(Locale.ROOT);
    if (!Set.of(Tenant.STATE_ACTIVE, Tenant.STATE_READ_ONLY, Tenant.STATE_SUSPENDED, Tenant.STATE_ARCHIVED).contains(target))
      throw new IllegalArgumentException("Unsupported tenant state");
    Tenant t = current();
    if (Tenant.STATE_ARCHIVED.equals(t.getLifecycleState()) && !Tenant.STATE_ARCHIVED.equals(target))
      throw new IllegalStateException("An archived tenant cannot be reactivated");
    String from = t.getLifecycleState();
    if (from.equals(target)) return t;
    t.setLifecycleState(target);
    t.setReadOnlyReason(Tenant.STATE_READ_ONLY.equals(target) ? reason : null);
    t.setSuspendedAt(Tenant.STATE_SUSPENDED.equals(target) ? Instant.now() : null);
    t.setArchivedAt(Tenant.STATE_ARCHIVED.equals(target) ? Instant.now() : null);
    Tenant saved = tenants.save(t);
    TenantLifecycleEvent event = new TenantLifecycleEvent();
    event.setTenantId(saved.getId());
    event.setEventType("STATE_CHANGED");
    event.setFromState(from);
    event.setToState(target);
    event.setReason(reason);
    event.setActor(actor);
    lifecycleEvents.save(event);
    audit.record(actor, "TENANT_STATE_CHANGED", String.valueOf(saved.getId()), "from=" + from + ",to=" + target);
    return saved;
  }

  public List<TenantLifecycleEvent> lifecycleHistory() {
    return lifecycleEvents.findByTenantIdOrderByIdDesc(tenant());
  }

  // ----------------------------------------------------------------------- quotas

  public List<TenantQuota> quotas() {
    var result = quotas.findByTenantIdOrderByQuotaKeyAsc(tenant());
    result.stream().filter(quota -> "export_rows_per_day".equals(quota.getQuotaKey()))
        .forEach(quota -> quota.setUsedValue(quotas.exportUsage(tenant(), DailyExportQuota.today())));
    return result;
  }

  /**
   * 管理员改额（QUOTA-GOVERNANCE 设计 R2 §5）：在调用方 REQUIRED 事务内先锁当前 tenants 行，
   * 再读取/创建/更新 tenant_quotas 行并写审计，锁序固定为 {@code tenants → tenant_quotas}。
   * 这样改额与同租户的 {@code DailyExportQuota.reserve/release} 串行：不存在“改额读到旧用量、
   * reserve 读到旧限额”的双旧快照。锁失败/租户不存在时在任何 quota 或审计写入之前失败关闭。
   */
  @Transactional(propagation = Propagation.REQUIRED)
  public TenantQuota setQuota(String key, long limit, boolean enforced, String actor) {
    String quotaKey = requireText(key, 60, "quotaKey");
    long tenantId = tenant();
    // 任何 quota 读取/写入之前取租户行锁；锁与后续读写处于同一事务（MANDATORY 保证）。
    tenantLock.lock(tenantId);
    TenantQuota quota = quotas.findByTenantIdAndQuotaKey(tenantId, quotaKey).orElseGet(() -> {
      TenantQuota created = new TenantQuota();
      created.setTenantId(tenantId);
      created.setQuotaKey(quotaKey);
      return created;
    });
    if (limit < 0) throw new IllegalArgumentException("Quota limit cannot be negative");
    if ("export_rows_per_day".equals(quotaKey)) quota.setUsedValue(quotas.exportUsage(tenantId, DailyExportQuota.today()));
    if (limit < quota.getUsedValue()) throw new IllegalStateException("Quota limit is below current usage");
    quota.setLimitValue(limit);
    quota.setEnforced(enforced);
    quota.setUpdatedAt(Instant.now());
    TenantQuota saved = quotas.save(quota);
    audit.record(actor, "QUOTA_UPDATED", quotaKey, "limit=" + limit + ",enforced=" + enforced);
    return saved;
  }

  /** Consumes quota units, failing closed when the tenant has exhausted an enforced limit. */
  @Transactional
  public void consumeQuota(String key, long amount, String actor) {
    TenantQuota quota = quotas.findByTenantIdAndQuotaKey(tenant(), key)
        .orElseThrow(() -> new IllegalStateException("Quota is not configured: " + key));
    if (amount <= 0) throw new IllegalArgumentException("Quota consumption must be positive");
    if (quota.isEnforced() && quota.getUsedValue() + amount > quota.getLimitValue())
      throw new IllegalStateException("Quota exceeded: " + key);
    quota.setUsedValue(quota.getUsedValue() + amount);
    quota.setUpdatedAt(Instant.now());
    quotas.save(quota);
  }

  /** Recomputes usage counters that are derived from rows rather than incremented. */
  @Transactional
  public void refreshDerivedUsage() {
    setUsed("members", members.findByTenantId(tenant()).size());
    setUsed("games", games.countByTenantId(tenant()));
    setUsed("environments", environments.countByTenantId(tenant()));
  }

  private void setUsed(String key, long used) {
    quotas.findByTenantIdAndQuotaKey(tenant(), key).ifPresent(quota -> {
      quota.setUsedValue(used);
      quota.setUpdatedAt(Instant.now());
      quotas.save(quota);
    });
  }

  // ------------------------------------------------------------------------ games

  public List<Game> games() {
    return games.findByTenantIdOrderByIdAsc(tenant());
  }

  public Game game(long id) {
    return games.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Game does not exist"));
  }

  @Transactional
  public Game createGame(Map<String, Object> body, String actor) {
    String key = requireKey(body.get("gameKey"), "gameKey");
    String name = requireText(body.get("name"), 160, "name");
    if (games.findByTenantIdAndGameKey(tenant(), key).isPresent())
      throw new IllegalStateException("Game key already exists");
    enforceQuota("games", 1);
    Game game = new Game();
    game.setTenantId(tenant());
    game.setGameKey(key);
    game.setName(name);
    game.setPackageName(optionalText(body.get("packageName"), 200));
    game.setPlatforms(optionalText(body.get("platforms"), 200) == null ? "PC" : optionalText(body.get("platforms"), 200));
    game.setDefaultRegion(optionalText(body.get("defaultRegion"), 60));
    game.setIconUrl(optionalText(body.get("iconUrl"), 500));
    game.setStatus(optionalText(body.get("status"), 30) == null ? "ACTIVE" : optionalText(body.get("status"), 30));
    Game saved = games.save(game);
    audit.record(actor, "GAME_CREATED", key, "gameId=" + saved.getId());
    refreshDerivedUsage();
    return saved;
  }

  @Transactional
  public Game updateGame(long id, Map<String, Object> body, String actor) {
    Game game = game(id);
    if (body.containsKey("name")) game.setName(requireText(body.get("name"), 160, "name"));
    if (body.containsKey("packageName")) game.setPackageName(optionalText(body.get("packageName"), 200));
    if (body.containsKey("platforms")) game.setPlatforms(requireText(body.get("platforms"), 200, "platforms"));
    if (body.containsKey("defaultRegion")) game.setDefaultRegion(optionalText(body.get("defaultRegion"), 60));
    if (body.containsKey("iconUrl")) game.setIconUrl(optionalText(body.get("iconUrl"), 500));
    if (body.containsKey("status")) game.setStatus(requireText(body.get("status"), 30, "status"));
    if (body.containsKey("enabled")) game.setEnabled(Boolean.parseBoolean(String.valueOf(body.get("enabled"))));
    game.setUpdatedAt(Instant.now());
    Game saved = games.save(game);
    audit.record(actor, "GAME_UPDATED", game.getGameKey(), "gameId=" + id);
    return saved;
  }

  // ------------------------------------------------------------------ environments

  public List<GameEnvironment> environments(Long gameId) {
    return gameId == null ? environments.findByTenantIdOrderByIdAsc(tenant())
        : environments.findByTenantIdAndGameIdOrderByIdAsc(tenant(), gameId);
  }

  public GameEnvironment environment(long id) {
    return environments.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Environment does not exist"));
  }

  @Transactional
  public GameEnvironment createEnvironment(long gameId, Map<String, Object> body, String actor) {
    Game game = game(gameId);
    String key = requireKey(body.get("environmentKey"), "environmentKey");
    String stage = requireText(body.get("stage"), 20, "stage").toUpperCase(Locale.ROOT);
    if (!Set.of("DEV", "STAGING", "PROD").contains(stage))
      throw new IllegalArgumentException("Environment stage must be DEV, STAGING or PROD");
    if (environments.findByTenantIdAndGameIdAndEnvironmentKey(tenant(), gameId, key).isPresent())
      throw new IllegalStateException("Environment key already exists for this game");
    enforceQuota("environments", 1);
    GameEnvironment environment = new GameEnvironment();
    environment.setTenantId(tenant());
    environment.setGameId(game.getId());
    environment.setEnvironmentKey(key);
    environment.setName(optionalText(body.get("name"), 120) == null ? game.getName() + " " + stage : optionalText(body.get("name"), 120));
    environment.setStage(stage);
    if (body.get("dataSourceId") != null) environment.setDataSourceId(Long.parseLong(String.valueOf(body.get("dataSourceId"))));
    updatePlayerLookup(environment, body);
    updatePlayerAssets(environment, body);
    updatePlayerItemGrant(environment, body);
    for (var target : PlayerModerationTarget.values()) updatePlayerModeration(environment, body, target);
    environment.setMaintenanceWindow(optionalText(body.get("maintenanceWindow"), 120));
    if (body.get("settings") != null) environment.setSettingsJson(writeSettings(body.get("settings")));
    GameEnvironment saved = environments.save(environment);
    audit.record(actor, "ENVIRONMENT_CREATED", game.getGameKey() + ":" + key, "environmentId=" + saved.getId());
    refreshDerivedUsage();
    return saved;
  }

  @Transactional
  public GameEnvironment updateEnvironment(long id, Map<String, Object> body, String actor) {
    GameEnvironment environment = environment(id);
    if (body.containsKey("version") && Long.parseLong(Objects.toString(body.get("version"), "")) != environment.getVersion())
      throw new com.gmweb.web.OperationConflictException("环境配置已变更，请刷新后重试");
    if (body.containsKey("name")) environment.setName(requireText(body.get("name"), 120, "name"));
    if (body.containsKey("status")) environment.setStatus(requireText(body.get("status"), 30, "status"));
    if (body.containsKey("maintenanceWindow")) environment.setMaintenanceWindow(optionalText(body.get("maintenanceWindow"), 120));
    if (body.containsKey("dataSourceId")) {
      Object value = body.get("dataSourceId");
      environment.setDataSourceId(value == null ? null : Long.parseLong(String.valueOf(value)));
    }
    if (body.containsKey("settings")) environment.setSettingsJson(writeSettings(body.get("settings")));
    updatePlayerLookup(environment, body);
    updatePlayerAssets(environment, body);
    updatePlayerItemGrant(environment, body);
    for (var target : PlayerModerationTarget.values()) updatePlayerModeration(environment, body, target);
    environment.setUpdatedAt(Instant.now());
    GameEnvironment saved = environments.saveAndFlush(environment);
    audit.record(actor, "ENVIRONMENT_UPDATED", String.valueOf(id), "status=" + saved.getStatus());
    return saved;
  }

  private void updatePlayerLookup(GameEnvironment environment, Map<String, Object> body) {
    if (!body.containsKey("playerLookupBindingId")) return;
    Object value = body.get("playerLookupBindingId");
    Long binding = value == null ? null : Long.valueOf(value.toString());
    if (binding != null) gamePlayers.bindingStamp(binding);
    environment.setPlayerLookupBindingId(binding);
  }

  public static boolean changesPlayerCapability(Map<String, Object> body) {
    if (body.containsKey("playerLookupBindingId") || body.containsKey("playerAssetsBindingId")
        || body.containsKey("playerItemGrantCommandKey") || body.containsKey("playerItemCatalogueBindingId")
        || body.containsKey("playerItemGrantMaxQuantity") || body.containsKey("playerItemGrantReceiptBindingId")) return true;
    for (var target : PlayerModerationTarget.values()) {
      if (body.containsKey(target.commandField) || body.containsKey(target.receiptField)) return true;
    }
    return false;
  }

  private void updatePlayerAssets(GameEnvironment environment, Map<String, Object> body) {
    if (body.containsKey("playerAssetsBindingId")) {
      Object value = body.get("playerAssetsBindingId");
      Long binding = value == null ? null : Long.valueOf(value.toString());
      if (binding != null) gamePlayers.assetBinding(binding);
      environment.setPlayerAssetsBindingId(binding);
    }
    if (environment.getPlayerAssetsBindingId() != null && environment.getPlayerLookupBindingId() == null)
      throw new IllegalArgumentException("角色资产需要角色查询绑定");
  }

  private void updatePlayerItemGrant(GameEnvironment environment, Map<String, Object> body) {
    if (body.containsKey("playerItemGrantCommandKey")) {
      String key = optionalText(body.get("playerItemGrantCommandKey"), 160);
      if (key != null && gamePlayers.publishedApprovalCommand(key, PlayerItemGrantCommand.KIND).isEmpty())
        throw new IllegalArgumentException("请选择已发布的物品发放审批命令");
      environment.setPlayerItemGrantCommandKey(key);
    }
    if (body.containsKey("playerItemCatalogueBindingId")) {
      Object value = body.get("playerItemCatalogueBindingId");
      Long binding = value == null ? null : Long.valueOf(value.toString());
      if (binding != null) gamePlayers.validateItemCatalogueBinding(binding);
      environment.setPlayerItemCatalogueBindingId(binding);
    }
    if (body.containsKey("playerItemGrantMaxQuantity")) {
      Object value = body.get("playerItemGrantMaxQuantity");
      Integer limit = value == null ? null : Integer.valueOf(value.toString());
      if (limit != null && (limit < 1 || limit > PlayerItemGrantCommand.MAX_QUANTITY))
        throw new IllegalArgumentException("单次物品发放额度必须在 1 到 " + PlayerItemGrantCommand.MAX_QUANTITY + " 之间");
      environment.setPlayerItemGrantMaxQuantity(limit);
    }
    if (body.containsKey("playerItemGrantReceiptBindingId")) {
      Object value = body.get("playerItemGrantReceiptBindingId");
      Long binding = value == null ? null : Long.valueOf(value.toString());
      if (binding != null) gamePlayers.itemGrantReceiptBinding(binding);
      environment.setPlayerItemGrantReceiptBindingId(binding);
    }
    if (environment.getPlayerItemGrantReceiptBindingId() != null && environment.getPlayerItemGrantCommandKey() == null)
      throw new IllegalArgumentException("发奖回执需要已配置的物品发放审批命令");
    if (environment.getPlayerItemGrantCommandKey() == null && environment.getPlayerItemGrantMaxQuantity() == null) return;
    if (environment.getPlayerLookupBindingId() == null || environment.getPlayerItemGrantCommandKey() == null
        || environment.getPlayerItemCatalogueBindingId() == null || environment.getPlayerItemGrantMaxQuantity() == null)
      throw new IllegalArgumentException("启用物品发放需要角色查询、物品目录、审批命令和单次额度");
  }

  private void updatePlayerModeration(GameEnvironment environment, Map<String, Object> body, PlayerModerationTarget target) {
    String action = switch (target) {
      case ACCOUNT -> "角色状态";
      case CHAT -> "角色聊天状态";
      case KICK -> "角色踢下线";
    };
    if (body.containsKey(target.commandField)) {
      String key = optionalText(body.get(target.commandField), 160);
      if (key != null && gamePlayers.statusCommand(key, target).isEmpty())
        throw new IllegalArgumentException("请选择已发布的" + action + "审批命令");
      target.setCommandKey(environment, key);
    }
    if (target.commandKey(environment) != null && environment.getPlayerLookupBindingId() == null)
      throw new IllegalArgumentException(action + "命令需要角色查询绑定");
    if (body.containsKey(target.receiptField)) {
      Object value = body.get(target.receiptField);
      Long binding = value == null ? null : Long.valueOf(value.toString());
      if (binding != null) gamePlayers.receiptBinding(binding);
      target.setReceiptBinding(environment, binding);
    }
    if (target.receiptBinding(environment) != null && target.commandKey(environment) == null)
      throw new IllegalArgumentException("请先配置" + action + "审批命令");
  }

  // ------------------------------------------------------------------------- teams

  public List<Team> teams() {
    return teams.findByTenantIdOrderByIdAsc(tenant());
  }

  public List<TeamMember> teamMembers(long teamId) {
    requireTeam(teamId);
    return teamMembers.findByTenantIdAndTeamId(tenant(), teamId);
  }

  @Transactional
  public Team createTeam(Map<String, Object> body, String actor) {
    String key = requireKey(body.get("teamKey"), "teamKey");
    if (teams.findByTenantIdAndTeamKey(tenant(), key).isPresent()) throw new IllegalStateException("Team key already exists");
    Team team = new Team();
    team.setTenantId(tenant());
    team.setTeamKey(key);
    team.setName(requireText(body.get("name"), 160, "name"));
    team.setDescription(optionalText(body.get("description"), 500));
    if (body.get("gameId") != null) team.setGameId(Long.parseLong(String.valueOf(body.get("gameId"))));
    Team saved = teams.save(team);
    audit.record(actor, "TEAM_CREATED", key, "teamId=" + saved.getId());
    return saved;
  }

  @Transactional
  public TeamMember addTeamMember(long teamId, long userId, String teamRole, String actor) {
    requireTeam(teamId);
    if (members.findByTenantIdAndUserId(tenant(), userId).isEmpty())
      throw new IllegalArgumentException("User is not a member of this tenant");
    TeamMember member = teamMembers.findByTenantIdAndTeamIdAndUserId(tenant(), teamId, userId).orElseGet(TeamMember::new);
    member.setTenantId(tenant());
    member.setTeamId(teamId);
    member.setUserId(userId);
    member.setTeamRole(teamRole == null || teamRole.isBlank() ? "MEMBER" : teamRole);
    member.setEnabled(true);
    TeamMember saved = teamMembers.save(member);
    audit.record(actor, "TEAM_MEMBER_ADDED", String.valueOf(teamId), "userId=" + userId);
    return saved;
  }

  @Transactional
  public void removeTeamMember(long teamId, long userId, String actor) {
    requireTeam(teamId);
    teamMembers.findByTenantIdAndTeamIdAndUserId(tenant(), teamId, userId).ifPresent(member -> {
      member.setEnabled(false);
      teamMembers.save(member);
      audit.record(actor, "TEAM_MEMBER_REMOVED", String.valueOf(teamId), "userId=" + userId);
    });
  }

  private Team requireTeam(long teamId) {
    return teams.findByTenantIdAndId(tenant(), teamId)
        .orElseThrow(() -> new IllegalArgumentException("Team does not exist"));
  }

  private void enforceQuota(String key, long amount) {
    TenantQuota quota = quotas.findByTenantIdAndQuotaKey(tenant(), key).orElse(null);
    if (quota == null || !quota.isEnforced()) return;
    if (quota.getUsedValue() + amount > quota.getLimitValue())
      throw new IllegalStateException("Quota exceeded: " + key);
  }

  private String requireKey(Object value, String field) {
    String text = requireText(value, 80, field);
    if (!text.matches("[a-z0-9][a-z0-9._-]{0,79}"))
      throw new IllegalArgumentException(field + " must use lowercase letters, digits, dot, dash or underscore");
    return text;
  }

  private String requireText(Object value, int max, String field) {
    String text = optionalText(value, max);
    if (text == null || text.isBlank()) throw new IllegalArgumentException(field + " is required");
    return text.trim();
  }

  private String optionalText(Object value, int max) {
    if (value == null) return null;
    String text = String.valueOf(value).trim();
    if (text.isEmpty()) return null;
    if (text.length() > max) throw new IllegalArgumentException("Field exceeds " + max + " characters");
    return text;
  }

  private String writeSettings(Object settings) {
    try {
      String json = settings instanceof String text ? text : new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(settings);
      if (json.length() > 4000) throw new IllegalArgumentException("Environment settings are too large");
      return json;
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalArgumentException("Environment settings are invalid");
    }
  }
}
