package com.gmweb.service;

import com.gmweb.model.OperationTask;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Owns the short transactions that settle or recover a claimed command. */
@Service
public class CommandTaskTransitions {
  private final OperationTaskRepository tasks;
  private final AuditService audit;
  private final CommandTaskAccess access;

  public CommandTaskTransitions(OperationTaskRepository tasks, AuditService audit, CommandTaskAccess access) {
    this.tasks = tasks;
    this.audit = audit;
    this.access = access;
  }

  OperationTask lock(long id) {
    return tasks.lockCommand(TenantContext.require(), id)
        .orElseThrow(() -> new IllegalArgumentException("Command task not found"));
  }

  @Transactional
  public Settlement settleExecution(OperationTask attempt, OperationExecutor.ExecutionResult result) {
    OperationTask current = lock(attempt.getId());
    if (!sameClaim(current, attempt)) return new Settlement(current, false);
    current.setSucceededItems(result.succeeded());
    current.setFailedItems(result.failed());
    current.setTargetCount(result.succeeded() + result.failed());
    current.setResultMessage(trim(result.message(), 2000));
    current.setFailureClass(null);
    current.setStatus(result.failed() == 0 ? OperationTask.SUCCEEDED
        : result.succeeded() > 0 ? OperationTask.PARTIAL_FAILED : OperationTask.FAILED);
    release(current);
    audit.record(current.getOperatorName(), "COMMAND_EXECUTED", current.getCommandKey(),
        "taskId=" + current.getId() + ",status=" + current.getStatus()
            + ",succeeded=" + result.succeeded() + ",failed=" + result.failed());
    return new Settlement(current, true);
  }

  @Transactional
  public Settlement fail(OperationTask attempt, String classification, String message) {
    OperationTask current = lock(attempt.getId());
    if (!sameClaim(current, attempt)) return new Settlement(current, false);
    current.setFailureClass(classification);
    current.setResultMessage(trim(message, 2000));
    release(current);
    if ("UNKNOWN".equals(classification)) {
      current.setStatus(OperationTask.MANUAL_REVIEW);
      current.setReviewReason(trim(message, 500));
      audit.record(current.getOperatorName(), "COMMAND_OUTCOME_UNKNOWN", current.getCommandKey(), "taskId=" + current.getId());
    } else if ("RETRYABLE".equals(classification) && current.getAttemptCount() < current.getMaxAttempts()) {
      current.setStatus(OperationTask.QUEUED);
      current.setNextAttemptAt(Instant.now().plusSeconds(Math.min(300, 1L << Math.min(8, current.getAttemptCount()))));
    } else {
      current.setStatus(OperationTask.FAILED);
    }
    return new Settlement(current, true);
  }

  public record Settlement(OperationTask task, boolean applied) {}

  @Transactional
  public boolean recover(OperationTask attempt) {
    OperationTask current = lock(attempt.getId());
    if (!sameClaim(current, attempt) || current.getLeaseUntil().isAfter(Instant.now())) return false;
    current.setStatus(OperationTask.MANUAL_REVIEW);
    current.setFailureClass("UNKNOWN");
    current.setReviewReason("Worker lease expired; verify the remote outcome before resubmission");
    release(current);
    audit.record("worker", "COMMAND_RECOVERED", current.getCommandKey(),
        "taskId=" + current.getId() + ",attempt=" + current.getAttemptCount());
    return true;
  }

  @Transactional
  public OperationTask settlePlayerReceipt(OperationTask observed, boolean applied, String actor) {
    OperationTask current = access.require(lock(observed.getId()), "command:approve");
    if (!OperationTask.MANUAL_REVIEW.equals(current.getStatus()) || !"UNKNOWN".equals(current.getFailureClass()))
      return current;
    String stamp = gameReceiptStamp(current);
    if (stamp == null || !Objects.equals(current.getExecutorKind(), observed.getExecutorKind()) || current.getWorkerId() != null
        || current.getLeaseUntil() != null || !Objects.equals(current.getOperationId(), observed.getOperationId())
        || !stamp.equals(gameReceiptStamp(observed)))
      throw new com.gmweb.web.OperationConflictException("任务状态已变更，请刷新");
    current.setSucceededItems(applied ? 1 : 0);
    current.setFailedItems(applied ? 0 : 1);
    current.setStatus(applied ? OperationTask.SUCCEEDED : OperationTask.FAILED);
    current.setFailureClass(applied ? null : "PERMANENT");
    current.setResultMessage(applied ? "已核验游戏回执，变更已应用" : "已核验游戏回执，游戏拒绝了变更");
    current.setReviewReason(null);
    audit.record(actor, current.getExecutorKind() + "_RECEIPT_RECONCILED", current.getCommandKey(),
        "taskId=" + current.getId() + ",operationId=" + current.getOperationId() + ",status=" + current.getStatus());
    return current;
  }

  static String gameReceiptStamp(OperationTask task) {
    if (PlayerItemGrantCommand.KIND.equals(task.getExecutorKind())) return task.getItemGrantReceiptStamp();
    return PlayerModerationTarget.forKind(task.getExecutorKind()) == null ? null : task.getPlayerStatusReceiptStamp();
  }

  private static boolean sameClaim(OperationTask current, OperationTask attempt) {
    return OperationTask.RUNNING.equals(current.getStatus()) && current.getWorkerId() != null
        && current.getLeaseUntil() != null && current.getWorkerId().equals(attempt.getWorkerId())
        && Objects.equals(current.getLeaseUntil(), attempt.getLeaseUntil())
        && current.getAttemptCount() == attempt.getAttemptCount();
  }

  private static void release(OperationTask task) {
    task.setLeaseUntil(null);
    task.setWorkerId(null);
    task.setNextAttemptAt(null);
  }

  private static String trim(String value, int max) {
    return value == null || value.length() <= max ? value : value.substring(0, max);
  }
}
