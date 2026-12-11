package com.gmweb.service;

import com.gmweb.model.DataSource;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.ModuleApiBinding;
import com.gmweb.model.OperationTask;
import com.gmweb.model.Zone;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.CommandDefinitionRepository;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.ModuleApiBindingRepository;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.util.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ServerStatusService {
  private static final Set<String> STATUSES = Set.of("ONLINE", "MAINTENANCE", "OFFLINE");
  private static final Set<String> BINDING_FIELDS = Set.of("primaryDataSourceId", "backupDataSourceId", "primaryApiBindingId", "backupApiBindingId");
  private final ZoneRepository zones;
  private final GameEnvironmentRepository environments;
  private final GameRepository games;
  private final DataSourceRepository dataSources;
  private final ModuleApiBindingRepository bindings;
  private final CommandDefinitionRepository commands;
  private final OperationTaskRepository tasks;
  private final AuditService audit;
  private final ServerSourceRoutes sourceRoutes;
  private final AuthorizationService authorization;

  public ServerStatusService(ZoneRepository zones, GameEnvironmentRepository environments, GameRepository games, DataSourceRepository dataSources,
      ModuleApiBindingRepository bindings, CommandDefinitionRepository commands, OperationTaskRepository tasks, AuditService audit,
      ServerSourceRoutes sourceRoutes, AuthorizationService authorization) {
    this.zones=zones; this.environments=environments; this.games=games; this.dataSources=dataSources; this.bindings=bindings; this.commands=commands; this.tasks=tasks; this.audit=audit; this.sourceRoutes=sourceRoutes;
    this.authorization = authorization;
  }
  private long tenant(){return TenantContext.require();}
  @Transactional(readOnly = true) public List<Zone> list(Long gameId, Long environmentId){
    requireScope(gameId == null ? TenantContext.gameId() : gameId, environmentId == null ? TenantContext.environmentId() : environmentId, TenantContext.zoneId());
    Long environment = environmentId == null ? TenantContext.environmentId() : environmentId;
    Long game = gameId == null ? TenantContext.gameId() : gameId;
    List<Zone> candidates = environment != null ? zones.findByTenantIdAndEnvironmentIdOrderBySortOrderAscIdAsc(tenant(),environment)
        : game != null ? zones.findByTenantIdAndGameIdOrderBySortOrderAscIdAsc(tenant(),game) : zones.findByTenantIdOrderBySortOrderAscIdAsc(tenant());
    List<Zone> visible = candidates.stream().filter(zone -> (game == null || game.equals(zone.getGameId())) && inScope(zone)).toList();
    sourceRoutes.populate(visible);
    return visible;
  }
  @Transactional(readOnly = true) public Zone get(long id) {
    return sourceRoutes.populate(zones.findByTenantIdAndId(tenant(), id).filter(this::inScope)
        .orElseThrow(() -> new IllegalArgumentException("区服不在当前范围")));
  }
  private Zone lock(long id) {
    return sourceRoutes.populate(zones.lockStatusTarget(tenant(), id).filter(this::inScope)
        .orElseThrow(() -> new IllegalArgumentException("区服不在当前范围")));
  }
  private boolean inScope(Zone zone) {
    return (TenantContext.gameId() == null || TenantContext.gameId().equals(zone.getGameId()))
        && (TenantContext.environmentId() == null || TenantContext.environmentId().equals(zone.getEnvironmentId()))
        && (TenantContext.zoneId() == null || TenantContext.zoneId().equals(zone.getId()));
  }
  private void requireScope(Long game, Long environment, Long zone) {
    if ((TenantContext.gameId() != null && !TenantContext.gameId().equals(game))
        || (TenantContext.environmentId() != null && !TenantContext.environmentId().equals(environment))
        || (TenantContext.zoneId() != null && !TenantContext.zoneId().equals(zone)))
      throw new IllegalArgumentException("区服不在当前范围");
  }

  @Transactional(readOnly = true) public BindingPlan bindingPlan(long id, Map<String, Object> input) {
    if (!BINDING_FIELDS.containsAll(input.keySet())) throw new IllegalArgumentException("区服改绑参数无效");
    Zone zone = get(id);
    requireNoActiveCommand(zone);
    Bindings current = Bindings.of(zone);
    Bindings proposed = current.merge(input);
    validateBindings(proposed);
    return new BindingPlan(zone.getVersion(), current, proposed,
        !Objects.equals(current.primaryApiBindingId(), proposed.primaryApiBindingId())
            || !Objects.equals(current.backupApiBindingId(), proposed.backupApiBindingId()),
        !current.equals(proposed));
  }

  @Transactional public Zone save(Long id,Map<String,Object>b,String actor){
    Zone z=id==null?new Zone():lock(id); z.setTenantId(tenant());
    if (id != null && b.containsKey("version") && !Objects.equals(exactLong(b.get("version")), z.getVersion()))
      throw new OperationConflictException("区服配置已变更，请重新加载并预览");
    var binding = observationBinding(z);
    String oldStatus = z.getStatus();
    String oldCommand = z.getStatusCommandKey();
    String oldLoginCommand = z.getLoginCommandKey();
    if (oldLoginCommand != null) requireLoginConfiguration(z);
    boolean enabled = z.isEnabled();
    Bindings currentBindings = Bindings.of(z);
    Bindings proposedBindings = currentBindings.merge(b);
    if(b.containsKey("name"))z.setName(text(b,"name",100)); else if(id==null)throw new IllegalArgumentException("name is required");
    if(b.containsKey("region"))z.setRegion(text(b,"region",100));
    if(b.containsKey("status"))z.setStatus(status(b.get("status")));
    if(b.containsKey("gameId"))z.setGameId(longOrNull(b.get("gameId")));
    else if (id == null) z.setGameId(TenantContext.gameId());
    if(b.containsKey("environmentId"))z.setEnvironmentId(longOrNull(b.get("environmentId")));
    else if (id == null) z.setEnvironmentId(TenantContext.environmentId());
    if(b.containsKey("sortOrder"))z.setSortOrder(integer(b.get("sortOrder"),0,100000));
    if(b.containsKey("recommended"))z.setRecommended(Boolean.parseBoolean(String.valueOf(b.get("recommended"))));
    if(b.containsKey("tags"))z.setTags(tags(b.get("tags")));
    if(b.containsKey("enabled"))z.setEnabled(Boolean.parseBoolean(String.valueOf(b.get("enabled"))));
    if(b.containsKey("capacity"))z.setCapacity(integer(b.get("capacity"),0,100000000));
    if(b.containsKey("onlineCount"))z.setOnlineCount(integer(b.get("onlineCount"),0,100000000));
    proposedBindings.apply(z);
    if (b.containsKey("statusCommandKey"))
      z.setStatusCommandKey(commandKey(b.get("statusCommandKey"), oldCommand, "ZONE_STATUS", "区服状态"));
    if (b.containsKey("loginCommandKey"))
      z.setLoginCommandKey(commandKey(b.get("loginCommandKey"), oldLoginCommand, ZoneLoginCommand.KIND, "区服登录"));
    if (id != null && (oldCommand != null || z.getStatusCommandKey() != null) && !Objects.equals(oldStatus, z.getStatus()))
      throw new IllegalArgumentException("此区服的状态变更需要通过审批命令");
    validate(z);
    requireScope(z.getGameId(), z.getEnvironmentId(), z.getId());
    if (z.getLoginCommandKey() != null && (oldLoginCommand == null || !binding.equals(observationBinding(z))))
      requireLoginConfiguration(z);
    if (z.getGameId() != null && games.findByTenantIdAndId(tenant(), z.getGameId()).filter(com.gmweb.model.Game::isEnabled).isEmpty())
      throw new IllegalArgumentException("游戏不在当前租户或已停用");
    boolean rebound = !binding.equals(observationBinding(z));
    boolean loginChanged = !Objects.equals(oldLoginCommand, z.getLoginCommandKey());
    if (rebound || enabled != z.isEnabled() || loginChanged || !Objects.equals(oldCommand, z.getStatusCommandKey())
        || !Objects.equals(oldStatus, z.getStatus()) || !currentBindings.equals(proposedBindings))
      requireNoActiveCommand(z);
    if (rebound) resetObservation(z);
    if (rebound || loginChanged) {
      z.setDesiredLoginOpen(null);
      z.setLoginSyncStatus(null);
    }
    if (!Objects.equals(oldStatus, z.getStatus()) || z.getSyncStatus() == null) updateSync(z);
    z.setUpdatedAt(Instant.now());
    Zone saved = zones.save(z);
    if (!Objects.equals(currentBindings.primaryDataSourceId(), proposedBindings.primaryDataSourceId())
        || !Objects.equals(currentBindings.backupDataSourceId(), proposedBindings.backupDataSourceId())
        || ((proposedBindings.primaryDataSourceId() != null || proposedBindings.backupDataSourceId() != null)
            && (!Objects.equals(binding.game(), z.getGameId()) || !Objects.equals(binding.environment(), z.getEnvironmentId()))))
      sourceRoutes.replace(saved);
    audit.record(actor, id == null ? "SERVER_CREATED" : "SERVER_UPDATED", String.valueOf(saved.getId()), summary(saved));
    return saved;
  }

  private String commandKey(Object value, String previous, String kind, String label) {
    String key = Objects.toString(value, "").strip();
    if (key.isEmpty()) return null;
    if (!key.matches("[a-z0-9][a-z0-9._-]{0,159}")) throw new IllegalArgumentException(label + "命令标识无效");
    if (!Objects.equals(previous, key) && commands.findByTenantIdAndCommandKey(tenant(), key)
        .filter(command -> "PUBLISHED".equals(command.getStatus()) && kind.equals(command.getExecutorKind())).isEmpty())
      throw new IllegalArgumentException(label + "审批命令不可用");
    return key;
  }

  private void requireLoginConfiguration(Zone zone) {
    var actor = SecurityContextHolder.getContext().getAuthentication();
    if (!authorization.hasResourcePermission(actor, "config:write", zone.getGameId(), zone.getEnvironmentId(), zone.getId()))
      throw new AccessDeniedException("缺少此区服的登录配置权限");
  }

  @Transactional(readOnly = true)
  public ZoneMaintenanceWindow.Preview maintenancePlan(long id, ZoneMaintenanceWindow.Draft draft) {
    requireMaintenanceConfiguration(get(id));
    return ZoneMaintenanceWindow.preview(draft);
  }

  @Transactional
  public ZoneMaintenanceWindow.View saveMaintenance(long id, ZoneMaintenanceWindow.Change change, String actor) {
    Zone zone = lock(id);
    requireMaintenanceConfiguration(zone);
    if (change == null || change.version() == null) throw new IllegalArgumentException("需要区服的当前版本");
    if (zone.getVersion() != change.version()) throw new OperationConflictException("区服配置已变更，请重新加载维护窗口");
    requireNoActiveCommand(zone);

    var draft = change.window();
    var plan = draft == null ? null : ZoneMaintenanceWindow.preview(draft);
    if (plan != null && !plan.valid()) throw new IllegalArgumentException("维护窗口校验失败，请重新预览");
    Instant start = plan == null ? null : plan.start().instant();
    Instant end = plan == null ? null : plan.end().instant();
    String timeZone = draft == null ? null : draft.timeZone();
    if (Objects.equals(zone.getMaintenanceStartsAt(), start) && Objects.equals(zone.getMaintenanceEndsAt(), end)
        && Objects.equals(zone.getMaintenanceZoneId(), timeZone)) return ZoneMaintenanceWindow.view(zone);

    var previous = ZoneMaintenanceWindow.view(zone);
    zone.setMaintenanceStartsAt(start);
    zone.setMaintenanceEndsAt(end);
    zone.setMaintenanceZoneId(timeZone);
    zone.setUpdatedAt(Instant.now());
    zones.saveAndFlush(zone);
    audit.record(actor, "SERVER_MAINTENANCE_WINDOW_CHANGED", Long.toString(id),
        "previous=" + previous + ",current=" + ZoneMaintenanceWindow.view(zone));
    return ZoneMaintenanceWindow.view(zone);
  }

  private void requireMaintenanceConfiguration(Zone zone) {
    var actor = SecurityContextHolder.getContext().getAuthentication();
    if (!authorization.hasResourcePermission(actor, "config:write", zone.getGameId(), zone.getEnvironmentId(), zone.getId()))
      throw new AccessDeniedException("缺少此区服的维护配置权限");
  }

  @Transactional public Zone changeStatus(long id, String target, String actor) {
    Zone zone = lock(id);
    String next = status(target);
    String current = status(zone.getStatus());
    if (current.equals(next)) return zone;
    requireNoActiveCommand(zone);
    if (zone.getStatusCommandKey() != null) throw new IllegalArgumentException("此区服的状态变更需要通过审批命令");
    if (!validTransition(current, next)) throw new IllegalArgumentException("Invalid server status transition: " + current + " -> " + next);
    if ("ONLINE".equals(next) && !checkBindings(zone).ready()) throw new IllegalStateException("Cannot open server: no enabled binding");
    zone.setStatus(next);
    updateSync(zone);
    zone.setUpdatedAt(Instant.now());
    Zone saved = zones.save(zone);
    audit.record(actor, "SERVER_DESIRED_STATUS_CHANGED", String.valueOf(id), "from=" + current + ",to=" + next);
    return saved;
  }

  Zone statusTarget(String commandKey, Map<String, Object> payload) {
    return statusTarget(commandKey, payload, false);
  }

  @Transactional public long reserveStatusCommand(String commandKey, Map<String, Object> payload, long taskId, String actor) {
    Zone zone = statusTarget(commandKey, payload, true);
    zone.setStatusCommandTaskId(taskId);
    zone.setSyncStatus("APPLYING");
    zone.setLastSyncAt(Instant.now());
    zones.saveAndFlush(zone);
    audit.record(actor, "SERVER_STATUS_DISPATCH_RESERVED", String.valueOf(zone.getId()), "taskId=" + taskId);
    return zone.getId();
  }

  private Zone statusTarget(String commandKey, Map<String, Object> payload, boolean lock) {
    Zone zone = commandZone(payload, lock);
    if (!zone.isEnabled() || !commandKey.equals(zone.getStatusCommandKey()))
      throw new IllegalArgumentException("区服未启用此状态命令");
    if (!(payload.get("status") instanceof String next) || !STATUSES.contains(next))
      throw new IllegalArgumentException("区服目标状态无效");
    if (!zone.getStatus().equals(next) && !validTransition(zone.getStatus(), next))
      throw new IllegalArgumentException("区服状态转换无效");
    return zone;
  }

  Zone loginTarget(String commandKey, Map<String, Object> payload) {
    return loginTarget(commandKey, payload, false);
  }

  private Zone loginTarget(String commandKey, Map<String, Object> payload, boolean lock) {
    Zone zone = commandZone(payload, lock);
    if (!zone.isEnabled() || !commandKey.equals(zone.getLoginCommandKey()) || zone.getGameId() == null
        || zone.getEnvironmentId() == null || environments.findByTenantIdAndId(tenant(), zone.getEnvironmentId())
            .filter(environment -> environment.isEnabled() && "ACTIVE".equals(environment.getStatus())
                && zone.getGameId().equals(environment.getGameId())).isEmpty()
        || games.findByTenantIdAndId(tenant(), zone.getGameId()).filter(com.gmweb.model.Game::isEnabled).isEmpty())
      throw new IllegalArgumentException("区服未启用此登录命令或游戏环境不可用");
    if (!(payload.get("expectedLoginOpen") instanceof Boolean expected)
        || !(payload.get("loginOpen") instanceof Boolean requested) || expected.equals(requested))
      throw new IllegalArgumentException("区服登录变更参数无效");
    if (!"HEALTHY".equals(zone.getHealthStatus()) || !expected.equals(zone.getObservedLoginOpen()))
      throw new OperationConflictException("请先成功探测游戏登录状态并重新预览");
    return zone;
  }

  private Zone commandZone(Map<String, Object> payload, boolean lock) {
    Long id = exactLong(payload.get("zoneId"));
    Long version = exactLong(payload.get("zoneVersion"));
    if (id == null || id < 1 || version == null || version < 0) throw new IllegalArgumentException("区服目标或版本无效");
    Zone zone = lock ? lock(id) : get(id);
    requireNoActiveCommand(zone);
    if (zone.getVersion() != version) throw new OperationConflictException("区服配置已变更，请重新预览");
    if (!(payload.get("reason") instanceof String reason) || reason.isBlank() || reason.length() > 500)
      throw new IllegalArgumentException("请输入 1 到 500 个字符的变更原因");
    return zone;
  }

  enum CommandOutcome { ACCEPTED, REJECTED, UNKNOWN }

  @Transactional public void recordStatusCommand(long id, long taskId, String status, CommandOutcome outcome, String actor) {
    Zone zone = lock(id);
    if (!Objects.equals(zone.getStatusCommandTaskId(), taskId)) throw new OperationConflictException("区服状态申请已变更，请重新探测");
    if (outcome == CommandOutcome.ACCEPTED) zone.setStatus(status(status));
    if (outcome != CommandOutcome.UNKNOWN) zone.setStatusCommandTaskId(null);
    zone.setSyncStatus(switch (outcome) {
      case ACCEPTED -> "PENDING";
      case REJECTED -> "COMMAND_REJECTED";
      case UNKNOWN -> "OUTCOME_UNKNOWN";
    });
    zone.setLastSyncAt(Instant.now());
    zone.setUpdatedAt(zone.getLastSyncAt());
    zones.saveAndFlush(zone);
    audit.record(actor, "SERVER_STATUS_COMMAND_RESULT", String.valueOf(id), "taskId=" + taskId + ",outcome=" + outcome);
  }

  @Transactional
  public void reserveLoginCommand(String commandKey, Map<String, Object> payload, long taskId, String actor) {
    Zone zone = loginTarget(commandKey, payload, true);
    zone.setLoginCommandTaskId(taskId);
    zone.setLoginSyncStatus("APPLYING");
    zones.saveAndFlush(zone);
    audit.record(actor, "SERVER_LOGIN_DISPATCH_RESERVED", String.valueOf(zone.getId()), "taskId=" + taskId);
  }

  @Transactional
  public void recordLoginCommand(long id, long taskId, boolean requested, CommandOutcome outcome, String actor) {
    Zone zone = lock(id);
    if (!Objects.equals(zone.getLoginCommandTaskId(), taskId))
      throw new OperationConflictException("区服登录申请已变更，请重新探测");
    if (outcome == CommandOutcome.ACCEPTED) zone.setDesiredLoginOpen(requested);
    if (outcome != CommandOutcome.UNKNOWN) zone.setLoginCommandTaskId(null);
    zone.setLoginSyncStatus(switch (outcome) {
      case ACCEPTED -> "PENDING";
      case REJECTED -> "COMMAND_REJECTED";
      case UNKNOWN -> "OUTCOME_UNKNOWN";
    });
    zone.setUpdatedAt(Instant.now());
    zones.saveAndFlush(zone);
    audit.record(actor, "SERVER_LOGIN_COMMAND_RESULT", String.valueOf(id),
        "taskId=" + taskId + ",loginOpen=" + requested + ",outcome=" + outcome);
  }

  private static void requireNoActiveCommand(Zone zone) {
    if (zone.getStatusCommandTaskId() != null)
      throw new OperationConflictException("此区服有待完成或核对的状态命令");
    if (zone.getLoginCommandTaskId() != null)
      throw new OperationConflictException("此区服有待完成或核对的登录命令");
  }

  private static Long exactLong(Object value) {
    if (!(value instanceof Number) && !(value instanceof String)) return null;
    try { return new java.math.BigDecimal(value.toString()).longValueExact(); }
    catch (ArithmeticException | NumberFormatException invalid) { return null; }
  }
  @Transactional public Zone recommend(long id,boolean value,String actor){Zone z=get(id);if(value){Health h=checkBindings(z);if(!h.ready())throw new IllegalStateException("Cannot recommend server: "+h.reason());}z.setRecommended(value);Zone s=zones.save(z);audit.record(actor,"SERVER_RECOMMENDATION_CHANGED",String.valueOf(id),"recommended="+value);return s;}
  @Transactional public Zone order(long id,int sortOrder,String actor){Zone z=get(id);z.setSortOrder(integer(sortOrder,0,100000));Zone s=zones.save(z);audit.record(actor,"SERVER_ORDER_CHANGED",String.valueOf(id),"sortOrder="+sortOrder);return s;}
  @Transactional public Zone toggle(long id, boolean enabled, String actor) {
    Zone zone = lock(id);
    if (zone.getLoginCommandKey() != null) requireLoginConfiguration(zone);
    if (zone.isEnabled() != enabled) requireNoActiveCommand(zone);
    zone.setEnabled(enabled);
    if (!enabled) zone.setRecommended(false);
    Zone saved = zones.save(zone);
    audit.record(actor, "SERVER_ENABLED_CHANGED", String.valueOf(id), "enabled=" + enabled);
    return saved;
  }
  @Transactional public Map<String, Object> recordProbe(long id, long expectedVersion, ServerStatusProbe.Result result, String actor) {
    Zone zone = lock(id);
    if (zone.getVersion() != expectedVersion)
      throw new OperationConflictException("区服配置已变更，请重新探测");
    Instant now = Instant.now();
    zone.setLastHealthAt(now);
    zone.setLastSyncAt(now);
    zone.setHealthStatus(result.health());
    boolean reconciled = reconcileCommand(zone, result, actor);
    recordLoginObservation(zone, result, actor);
    if (result.observed() != null) {
      zone.setObservedStatus(result.observed());
      zone.setObservedOnlineCount(result.onlineCount());
      zone.setObservedLoginOpen(result.loginOpen());
      zone.setObservedAt(now);
      if (reconciled) zone.setSyncStatus(Objects.equals(result.observed(), zone.getStatus()) ? "MATCHED" : "DRIFTED");
    } else if (reconciled) {
      zone.setSyncStatus("UNKNOWN".equals(result.health()) ? "NOT_CONFIGURED" : "PROBE_FAILED");
    }
    zones.saveAndFlush(zone);
    audit.record(actor, "SERVER_HEALTH_CHECK", String.valueOf(id), "health=" + zone.getHealthStatus() + ",sync=" + zone.getSyncStatus());
    return Map.of("serverId", id, "healthStatus", zone.getHealthStatus(), "ready", result.observed() != null,
        "syncStatus", zone.getSyncStatus());
  }

  private boolean reconcileCommand(Zone zone, ServerStatusProbe.Result result, String actor) {
    Long taskId = zone.getStatusCommandTaskId();
    if (taskId == null) return true;
    if (result.observed() == null) return false;
    if (!awaitingRemoteReview(taskId)) return false;
    zone.setStatusCommandTaskId(null);
    audit.record(actor, "SERVER_STATUS_RECONCILED", String.valueOf(zone.getId()), "taskId=" + taskId + ",observed=" + result.observed());
    return true;
  }

  private void recordLoginObservation(Zone zone, ServerStatusProbe.Result result, String actor) {
    if (zone.getLoginCommandKey() == null) return;
    Long taskId = zone.getLoginCommandTaskId();
    if (taskId != null) {
      if (result.loginOpen() == null || !awaitingRemoteReview(taskId)) return;
      zone.setLoginCommandTaskId(null);
      audit.record(actor, "SERVER_LOGIN_RECONCILED", String.valueOf(zone.getId()),
          "taskId=" + taskId + ",observed=" + result.loginOpen());
    }
    if (result.loginOpen() == null) zone.setLoginSyncStatus("PROBE_UNKNOWN");
    else if (zone.getDesiredLoginOpen() == null) zone.setLoginSyncStatus("OBSERVED");
    else zone.setLoginSyncStatus(zone.getDesiredLoginOpen().equals(result.loginOpen()) ? "MATCHED" : "DRIFTED");
  }

  private boolean awaitingRemoteReview(long taskId) {
    return tasks.findByTenantIdAndId(tenant(), taskId).filter(task -> task.getWorkerId() == null
        && OperationTask.MANUAL_REVIEW.equals(task.getStatus()) && "UNKNOWN".equals(task.getFailureClass())).isPresent();
  }

  private static ObservationBinding observationBinding(Zone zone) {
    return new ObservationBinding(zone.getGameId(), zone.getEnvironmentId(), zone.getPrimaryApiBindingId(), zone.getBackupApiBindingId());
  }

  private static void resetObservation(Zone zone) {
    zone.setObservedStatus(null);
    zone.setObservedOnlineCount(null);
    zone.setObservedLoginOpen(null);
    zone.setObservedAt(null);
    zone.setHealthStatus("UNKNOWN");
    zone.setLastHealthAt(null);
    zone.setLastSyncAt(null);
    updateSync(zone);
  }

  private static void updateSync(Zone zone) {
    if (zone.getPrimaryApiBindingId() == null && zone.getBackupApiBindingId() == null) zone.setSyncStatus("NOT_CONFIGURED");
    else zone.setSyncStatus(Objects.equals(zone.getObservedStatus(), zone.getStatus()) ? "MATCHED" : "PENDING");
  }

  private record ObservationBinding(Long game, Long environment, Long primaryApi, Long backupApi) {}
  @Transactional public void delete(long id, String actor) {
    Zone zone = lock(id);
    if (zone.getLoginCommandKey() != null) requireLoginConfiguration(zone);
    requireNoActiveCommand(zone);
    sourceRoutes.remove(zone);
    zones.delete(zone);
    audit.record(actor, "SERVER_DELETED", String.valueOf(id), summary(zone));
  }
  private void validate(Zone zone) {
    if (zone.getName() == null || zone.getName().isBlank()) throw new IllegalArgumentException("name is required");
    status(zone.getStatus());
    if (zone.getEnvironmentId() != null) {
      GameEnvironment environment = environments.findByTenantIdAndId(tenant(), zone.getEnvironmentId())
          .orElseThrow(() -> new IllegalArgumentException("environmentId is not available"));
      if (zone.getGameId() != null && !zone.getGameId().equals(environment.getGameId()))
        throw new IllegalArgumentException("environment does not belong to game");
      zone.setGameId(environment.getGameId());
    }
    if (zone.getGameId() != null && zone.getGameId() <= 0) throw new IllegalArgumentException("gameId is invalid");
    if (zone.getLoginCommandKey() != null && (zone.getEnvironmentId() == null
        || (zone.getPrimaryApiBindingId() == null && zone.getBackupApiBindingId() == null)))
      throw new IllegalArgumentException("区服登录命令需要游戏环境和状态探测 API");
    validateBindings(Bindings.of(zone));
    if (zone.isRecommended() && !checkBindings(zone).ready())
      throw new IllegalArgumentException("recommended server requires an enabled API or data source binding");
  }

  private void validateBindings(Bindings value) {
    if (value.primaryDataSourceId() != null && Objects.equals(value.primaryDataSourceId(), value.backupDataSourceId()))
      throw new IllegalArgumentException("主备数据源不能相同");
    if (value.primaryApiBindingId() != null && Objects.equals(value.primaryApiBindingId(), value.backupApiBindingId()))
      throw new IllegalArgumentException("主备探测 API 不能相同");
    refSource(value.primaryDataSourceId());
    refSource(value.backupDataSourceId());
    refBinding(value.primaryApiBindingId());
    refBinding(value.backupApiBindingId());
  }

  public record BindingPlan(long version, Bindings current, Bindings proposed, boolean resetsObservation, boolean changed) {}

  public record Bindings(Long primaryDataSourceId, Long backupDataSourceId, Long primaryApiBindingId, Long backupApiBindingId) {
    static Bindings of(Zone zone) {
      return new Bindings(zone.getPrimaryDataSourceId(), zone.getBackupDataSourceId(), zone.getPrimaryApiBindingId(), zone.getBackupApiBindingId());
    }
    Bindings merge(Map<String, Object> input) {
      return new Bindings(id(input, "primaryDataSourceId", primaryDataSourceId), id(input, "backupDataSourceId", backupDataSourceId),
          id(input, "primaryApiBindingId", primaryApiBindingId), id(input, "backupApiBindingId", backupApiBindingId));
    }
    void apply(Zone zone) {
      zone.setPrimaryDataSourceId(primaryDataSourceId);
      zone.setBackupDataSourceId(backupDataSourceId);
      zone.setPrimaryApiBindingId(primaryApiBindingId);
      zone.setBackupApiBindingId(backupApiBindingId);
    }
    private static Long id(Map<String, Object> input, String key, Long current) {
      return input.containsKey(key) ? longOrNull(input.get(key)) : current;
    }
  }
  private void refSource(Long id){if(id!=null&&dataSources.findByTenantIdAndId(tenant(),id).filter(DataSource::isEnabled).filter(item -> !"MANAGED".equals(item.getSourceType())).isEmpty())throw new IllegalArgumentException("data source binding is unavailable");}
  private void refBinding(Long id){if(id!=null&&bindings.findByTenantIdAndId(tenant(),id).filter(ModuleApiBinding::isEnabled).isEmpty())throw new IllegalArgumentException("API binding is unavailable");}
  private Health checkBindings(Zone z){boolean source=(z.getPrimaryDataSourceId()!=null&&dataSources.findByTenantIdAndId(tenant(),z.getPrimaryDataSourceId()).filter(DataSource::isEnabled).filter(item -> !"MANAGED".equals(item.getSourceType())).isPresent())||(z.getBackupDataSourceId()!=null&&dataSources.findByTenantIdAndId(tenant(),z.getBackupDataSourceId()).filter(DataSource::isEnabled).filter(item -> !"MANAGED".equals(item.getSourceType())).isPresent());boolean api=(z.getPrimaryApiBindingId()!=null&&bindings.findByTenantIdAndId(tenant(),z.getPrimaryApiBindingId()).filter(ModuleApiBinding::isEnabled).isPresent())||(z.getBackupApiBindingId()!=null&&bindings.findByTenantIdAndId(tenant(),z.getBackupApiBindingId()).filter(ModuleApiBinding::isEnabled).isPresent());return new Health(source||api,source||api?"bindings available":"no enabled API or data source binding");}
  private static boolean validTransition(String a,String b){return ("ONLINE".equals(a)&&"MAINTENANCE".equals(b))||("MAINTENANCE".equals(a)&&Set.of("ONLINE","OFFLINE").contains(b))||("OFFLINE".equals(a)&&"MAINTENANCE".equals(b));}
  private static String status(Object v){String s=Objects.toString(v,"OFFLINE").toUpperCase(Locale.ROOT);if(!STATUSES.contains(s))throw new IllegalArgumentException("status must be ONLINE, MAINTENANCE or OFFLINE");return s;}
  private static String text(Map<String,Object>b,String k,int max){String s=Objects.toString(b.get(k),"").trim();if(s.isBlank()||s.length()>max)throw new IllegalArgumentException(k+" is invalid");return s;}
  private static Long longOrNull(Object v){return v==null||String.valueOf(v).isBlank()?null:Long.valueOf(String.valueOf(v));}
  private static int integer(Object v,int min,int max){int n=Integer.parseInt(String.valueOf(v));if(n<min||n>max)throw new IllegalArgumentException("number is out of range");return n;}
  private static String tags(Object value){if(value instanceof Collection<?> c)return String.join(",",c.stream().map(String::valueOf).map(String::trim).filter(s->!s.isBlank()).distinct().limit(30).toList());String s=Objects.toString(value,"");if(s.length()>500)throw new IllegalArgumentException("tags are too long");return s;}
  private static String summary(Zone z){return "name="+z.getName()+",status="+z.getStatus()+",gameId="+z.getGameId()+",environmentId="+z.getEnvironmentId();}
  private record Health(boolean ready,String reason){}
}
