package com.gmweb.web;

import com.gmweb.model.OperationTask;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Map;

public record CommandTaskView(Long id, String commandKey, String status, String operatorName, Long gameId,
    Long environmentId, Long zoneId, Long commandVersion, String commandDestinationStamp, int targetCount,
    int succeededItems, int failedItems, String resultMessage, String reviewReason, int attemptCount,
    String workerId, Instant leaseUntil, String failureClass, Instant createdAt, Instant updatedAt,
    Map<String, Object> impact, String operationId, boolean canReconcilePlayerStatus, boolean canReconcileItemGrant,
    Long itemGrantBatchId) {
  @JsonProperty("idText")
  public String idText() {
    return id.toString();
  }

  @JsonProperty("itemGrantBatchIdText")
  public String itemGrantBatchIdText() {
    return itemGrantBatchId == null ? null : itemGrantBatchId.toString();
  }

  static CommandTaskView of(OperationTask task, ObjectMapper mapper) {
    boolean unknown = OperationTask.MANUAL_REVIEW.equals(task.getStatus()) && "UNKNOWN".equals(task.getFailureClass());
    return new CommandTaskView(task.getId(), task.getCommandKey(), task.getStatus(), task.getOperatorName(), task.getGameId(),
        task.getEnvironmentId(), task.getZoneId(), task.getCommandVersion(), task.getCommandDestinationStamp(), task.getTargetCount(),
        task.getSucceededItems(), task.getFailedItems(), task.getResultMessage(), task.getReviewReason(), task.getAttemptCount(),
        task.getWorkerId(), task.getLeaseUntil(), task.getFailureClass(), task.getCreatedAt(), task.getUpdatedAt(), impact(task, mapper),
        task.getOperationId(), unknown && task.getPlayerStatusReceiptStamp() != null, unknown && task.getItemGrantReceiptStamp() != null,
        task.getItemGrantBatchId());
  }

  private static Map<String, Object> impact(OperationTask task, ObjectMapper mapper) {
    if (task.getCommandReviewSummary() == null) return Map.of();
    try {
      return mapper.readValue(task.getCommandReviewSummary(), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
    } catch (JsonProcessingException invalid) {
      return Map.of();
    }
  }
}
