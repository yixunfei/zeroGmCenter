package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.CommandDefinition;
import com.gmweb.model.Player;
import com.gmweb.model.RedeemCodeBatch;
import com.gmweb.model.Zone;
import com.gmweb.repo.PlayerRepository;
import com.gmweb.repo.RedeemCodeBatchRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Target resolution and side-effect-free preview for declarative commands (roadmap 4.4).
 *
 * <p>Preview returns the target count, samples, risk, estimated duration and quota
 * consumption. It never persists an entity and never calls a remote gateway, so an
 * operator can safely inspect a high-risk action before confirming it.
 */
@Service
public class OperationPreviewService {
  private final PlayerRepository players;
  private final ZoneRepository zones;
  private final RedeemCodeBatchRepository batches;
  private final ServerStatusService servers;
  private final PlayerStatusCommand playerStatus;
  private final PlayerItemGrantCommand itemGrants;
  private final ObjectMapper mapper;

  public OperationPreviewService(PlayerRepository players, ZoneRepository zones, RedeemCodeBatchRepository batches, ServerStatusService servers,
      PlayerStatusCommand playerStatus, PlayerItemGrantCommand itemGrants, ObjectMapper mapper) {
    this.players = players;
    this.zones = zones;
    this.batches = batches;
    this.servers = servers;
    this.playerStatus = playerStatus;
    this.itemGrants = itemGrants;
    this.mapper = mapper;
  }

  private long tenant() {
    return TenantContext.require();
  }

  public Map<String, Object> preview(CommandDefinition definition, Map<String, Object> payload) {
    Map<String, Object> body = payload == null ? Map.of() : payload;
    List<String> errors = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
    Map<String, Object> normalized = new LinkedHashMap<>(body);
    List<Map<String, Object>> samples = new ArrayList<>();
    long targetCount = 0;
    String receiptStamp = null;

    Map<String, Object> targetSpec = read(definition.getTargetSpecJson());
    String targetKind = Objects.toString(targetSpec.getOrDefault("kind", "PLAYER"), "PLAYER").toUpperCase(Locale.ROOT);
    switch (targetKind) {
      case "PLAYER" -> {
        List<String> ids = stringList(body.get("targetPlayerIds"));
        if (ids.isEmpty()) ids = stringList(body.get("playerIds"));
        if (ids.isEmpty() && body.containsKey("accountId")) ids = List.of(String.valueOf(body.get("accountId")));
        if (ids.isEmpty()) {
          errors.add("targetPlayerIds is required for a player-targeted command");
        } else {
          Set<Long> selectedPlayers = new HashSet<>();
          for (String id : ids) {
            Optional<Player> found = id.matches("\\d+") ? players.findByTenantIdAndId(tenant(), Long.parseLong(id))
                : players.findByTenantIdAndAccountId(tenant(), id);
            if (found.isEmpty()) {
              errors.add("Player is not available in this tenant: " + id);
            } else if (!selectedPlayers.add(found.get().getId())) {
              errors.add("请移除重复选择的玩家");
            } else if (samples.size() < 5) {
              samples.add(Map.of("id", found.get().getId(), "accountId", mask(found.get().getAccountId()),
                  "status", found.get().getStatus()));
            }
          }
          targetCount = selectedPlayers.size();
        }
        normalized.put("targetPlayerIds", ids);
      }
      case "ZONE" -> {
        List<String> names = stringList(body.get("regions"));
        if (names.isEmpty()) names = stringList(body.get("zones"));
        targetCount = names.isEmpty() ? zones.findByTenantId(tenant()).size() : names.size();
        for (Zone zone : zones.findByTenantId(tenant())) {
          if (samples.size() >= 5) break;
          samples.add(Map.of("name", zone.getName(), "region", Objects.toString(zone.getRegion(), ""),
              "status", zone.getStatus()));
        }
      }
      case "ZONE_STATUS", ZoneLoginCommand.KIND -> {
        if (!targetKind.equals(definition.getExecutorKind()) || !definition.isApprovalRequired()) {
          errors.add("区服命令需要受控执行器和审批");
        } else {
          try {
            boolean login = ZoneLoginCommand.KIND.equals(targetKind);
            Zone zone = login ? servers.loginTarget(definition.getCommandKey(), body) : servers.statusTarget(definition.getCommandKey(), body);
            targetCount = 1;
            Map<String, Object> sample = new LinkedHashMap<>();
            sample.put("id", zone.getId());
            sample.put("gameId", zone.getGameId());
            sample.put("environmentId", zone.getEnvironmentId());
            sample.put("name", zone.getName());
            sample.put("status", zone.getStatus());
            if (login) sample.put("observedLoginOpen", zone.getObservedLoginOpen());
            samples.add(sample);
            warnings.add(login ? "区服 " + zone.getName() + " 将申请" + (Boolean.TRUE.equals(body.get("loginOpen")) ? "开放" : "关闭") + "登录"
                : "区服 " + zone.getName() + " 将申请设为 " + body.get("status"));
          } catch (IllegalArgumentException invalid) {
            errors.add(invalid.getMessage());
          }
        }
      }
      case PlayerStatusCommand.KIND, PlayerChatCommand.KIND, PlayerKickCommand.KIND -> {
        if (!targetKind.equals(definition.getExecutorKind()) || !definition.isApprovalRequired()) {
          errors.add("角色状态命令需要受控执行器和审批");
        } else {
          var preview = playerStatus.preview(definition, body);
          warnings.add(preview.message());
          receiptStamp = preview.receiptStamp();
          targetCount = 1;
        }
      }
      case PlayerItemGrantCommand.KIND -> {
        if (!targetKind.equals(definition.getExecutorKind()) || !definition.isApprovalRequired())
          errors.add("物品发放需要受控执行器和审批");
        else {
          var preview = itemGrants.preview(definition, body);
          warnings.add(preview.message());
          receiptStamp = preview.receiptStamp();
          targetCount = 1;
        }
      }
      case "BATCH" -> {
        String batchId = Objects.toString(body.get("batchId"), null);
        if (batchId == null) {
          errors.add("batchId is required for a batch-targeted command");
        } else {
          Optional<RedeemCodeBatch> batch = batches.findByTenantIdAndId(tenant(), Long.parseLong(batchId))
              .filter(candidate -> candidate.getGameEnvironmentId() == null);
          if (batch.isEmpty()) errors.add("Batch is not available in this tenant");
          else targetCount = batch.get().getQuantity();
        }
      }
      case "ALL" -> {
        targetCount = players.findByTenantId(tenant()).size();
        warnings.add("This command targets every player in the tenant");
      }
      default -> errors.add("Unsupported target kind: " + targetKind);
    }

    Map<String, Object> quota = read(definition.getPreviewSpecJson());
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("commandKey", definition.getCommandKey());
    result.put("dryRun", true);
    result.put("valid", errors.isEmpty());
    result.put("targetKind", targetKind);
    result.put("targetCount", Math.max(0, targetCount));
    result.put("samples", samples);
    result.put("errors", errors);
    result.put("warnings", warnings);
    result.put("riskLevel", definition.getRiskLevel());
    result.put("approvalRequired", definition.isApprovalRequired());
    result.put("estimatedDurationSeconds", Math.max(1, targetCount / 50));
    result.put("estimatedQuota", quota.getOrDefault("quotaKey", "task_concurrency"));
    result.put("normalizedBody", normalized);
    if (receiptStamp != null) result.put("gameReceiptStamp", receiptStamp);
    return result;
  }

  private String mask(String value) {
    if (value == null) return null;
    return value.length() <= 4 ? "***" : value.charAt(0) + "***" + value.charAt(value.length() - 1);
  }

  private List<String> stringList(Object value) {
    List<String> result = new ArrayList<>();
    if (value instanceof Collection<?> collection) {
      for (Object item : collection) if (item != null) result.add(String.valueOf(item));
    } else if (value instanceof String text && !text.isBlank()) {
      result.add(text);
    }
    return result;
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> read(String json) {
    if (json == null || json.isBlank()) return new LinkedHashMap<>();
    try {
      return mapper.readValue(json, Map.class);
    } catch (Exception e) {
      throw new IllegalArgumentException("Command specification is invalid");
    }
  }
}
