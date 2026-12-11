package com.gmweb.service;

import com.gmweb.model.LifecycleCommand;
import com.gmweb.model.OutboxEvent;
import com.gmweb.security.TenantContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/** Delivers outbox events. Claiming and handling are deliberately serialized per application instance. */
@Component
public class OutboxWorker {
  private final com.gmweb.repo.OutboxEventRepository events;
  private final OutboxService outbox;
  private final WorkflowService workflows;
  private final LifecycleCommandService lifecycleCommands;
  private final String workerId = "outbox-" + UUID.randomUUID();

  public OutboxWorker(com.gmweb.repo.OutboxEventRepository events, OutboxService outbox,
      WorkflowService workflows, LifecycleCommandService lifecycleCommands) {
    this.events = events;
    this.outbox = outbox;
    this.workflows = workflows;
    this.lifecycleCommands = lifecycleCommands;
  }

  @Scheduled(fixedDelayString = "${outbox.worker.fixed-delay-ms:1000}")
  public void publishDue() {
    processOnce();
  }

  /** Public deterministic drain hook for tests, operators, and synchronous dispatchers. */
  public synchronized int processOnce() {
    int processed = 0;
    java.util.LinkedHashSet<Long> ids = new java.util.LinkedHashSet<>();
    // Read the current rows directly: this avoids a stale query snapshot hiding an
    // envelope committed immediately before a manual drain.
    for (OutboxEvent event : events.findAll()) {
      if (java.util.Set.of("PENDING", "RETRY_WAIT", "CLAIMED").contains(event.getStatus())) ids.add(event.getId());
    }
    for (Long id : ids) {
      if (process(id, false)) processed++;
    }
    // Recovery path also executes a command that was claimed by a concurrent scheduler.
    for (LifecycleCommand command : lifecycleCommands.listAllQueued()) {
      if (command.getId() == null) continue;
      TenantContext.set(command.getTenantId());
      try {
        lifecycleCommands.execute(command.getId());
        events.findAll().stream().filter(e -> "LIFECYCLE_COMMAND_EXECUTE".equals(e.getEventType())
            && String.valueOf(command.getId()).equals(e.getAggregateId())).findFirst()
            .ifPresent(e -> outbox.markPublished(e.getId()));
        processed++;
      } catch (Exception ignored) {
        // execute persists its terminal/retry state.
      } finally { TenantContext.clear(); }
    }
    return processed;
  }

  private boolean process(Long id, boolean alreadyClaimed) {
    OutboxEvent event = null;
    try {
      event = events.findById(id).orElseThrow();
      if (!alreadyClaimed && !outbox.claim(id, workerId)) {
        return false;
      }
      TenantContext.set(event.getTenantId());
      if ("LIFECYCLE_COMMAND_EXECUTE".equals(event.getEventType())) {
        // aggregateId is the lifecycle_commands id, not the workflow instance id.
        LifecycleCommand command = lifecycleCommands.execute(Long.parseLong(event.getAggregateId()));
        if ("RETRY_WAIT".equals(command.getStatus()) || "RUNNING".equals(command.getStatus())
            || "QUEUED".equals(command.getStatus())) {
          outbox.markFailure(id, command.getLastError(), 5);
        } else {
          // FAILED, DEAD_LETTER, and successful terminal command states are acknowledged.
          outbox.markPublished(id);
        }
      } else {
        workflows.handleEvent(event);
        outbox.markPublished(id);
      }
      return true;
    } catch (Exception ex) {
      try {
        if (event != null && "LIFECYCLE_COMMAND_EXECUTE".equals(event.getEventType())) {
          try {
            LifecycleCommand command = lifecycleCommands.get(Long.parseLong(event.getAggregateId()));
            if ("FAILED".equals(command.getStatus()) || "MANUAL_REVIEW".equals(command.getStatus())
                || "DEAD_LETTER".equals(command.getStatus())) {
              outbox.markPublished(id);
            } else {
              outbox.markFailure(id, ex.getMessage(), 5);
            }
          } catch (Exception ignored) {
            outbox.markFailure(id, ex.getMessage(), 5);
          }
        } else {
          outbox.markFailure(id, ex.getMessage(), 5);
        }
      } catch (Exception ignored) {
        // Delivery must not stop the worker from handling subsequent events.
      }
      return true;
    } finally {
      TenantContext.clear();
    }
  }
}
