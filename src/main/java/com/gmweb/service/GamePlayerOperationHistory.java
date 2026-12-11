package com.gmweb.service;

import com.gmweb.model.GameEnvironment;
import com.gmweb.model.OperationTask;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

@Service
public class GamePlayerOperationHistory {
  private static final int PAGE_SIZE = 20;
  private static final Set<String> FILTERABLE_STATUSES = Set.of(OperationTask.PENDING_APPROVAL, OperationTask.QUEUED,
      OperationTask.RUNNING, OperationTask.SUCCEEDED, OperationTask.PARTIAL_FAILED, OperationTask.FAILED,
      OperationTask.CANCELLED, OperationTask.MANUAL_REVIEW);
  private final GamePlayerLookup players;
  private final OperationTaskRepository tasks;

  public GamePlayerOperationHistory(GamePlayerLookup players, OperationTaskRepository tasks) {
    this.players = players;
    this.tasks = tasks;
  }

  public boolean available(GameEnvironment environment) {
    return players.hasPermission("command:read", environment);
  }

  public Page list(String characterId, Long beforeId, String kind, String status) {
    var environment = players.environment();
    players.requireRead(environment);
    players.requirePermission("command:read", environment);
    GamePlayerLookup.validateCharacterId(characterId);
    if (beforeId != null && beforeId < 1) throw new IllegalArgumentException("无效的操作记录分页位置");
    if (kind != null && !PlayerOperationTarget.supportsKind(kind))
      throw new IllegalArgumentException("无效的角色操作类型");
    if (status != null && !FILTERABLE_STATUSES.contains(status))
      throw new IllegalArgumentException("无效的角色操作状态");
    var rows = tasks.playerOperations(TenantContext.require(), environment.getGameId(), environment.getId(),
        PlayerOperationTarget.digest(characterId), beforeId, kind, status, PageRequest.of(0, PAGE_SIZE + 1));
    var items = rows.stream().limit(PAGE_SIZE)
        .map(row -> new Entry(row.getId().toString(), row.getExecutorKind(), row.getStatus(),
            row.getFailedItems(), OperationTask.currentFailureClass(row.getStatus(), row.getFailureClass()),
            row.getCreatedAt(), row.getUpdatedAt()))
        .toList();
    return new Page(items, rows.size() > PAGE_SIZE ? items.get(PAGE_SIZE - 1).taskId() : null);
  }

  public record Entry(String taskId, String kind, String status, int failedItems, String failureClass,
      Instant createdAt, Instant updatedAt) {}
  public record Page(List<Entry> items, String nextBeforeId) {}
}
