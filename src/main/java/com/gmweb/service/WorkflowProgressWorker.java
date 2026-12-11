package com.gmweb.service;

import com.gmweb.repo.WorkflowInstanceRepository;
import com.gmweb.security.BackgroundExecutionContext;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class WorkflowProgressWorker {
  private static final Logger log = LoggerFactory.getLogger(WorkflowProgressWorker.class);
  private static final PageRequest PAGE = PageRequest.of(0, 40);
  private final WorkflowInstanceRepository instances;
  private final WorkflowService workflows;
  private long after;

  WorkflowProgressWorker(WorkflowInstanceRepository instances, WorkflowService workflows) {
    this.instances = instances;
    this.workflows = workflows;
  }

  @Scheduled(fixedDelayString = "${app.workflow.progress-delay-ms:3000}")
  public void poll() {
    var pending = instances.progressCandidates(after, Instant.now(), PAGE);
    for (var item : pending) {
      try (var ignored = new BackgroundExecutionContext(item.getTenantId(), null, null, null)) {
        workflows.reconcileProgress(item.getId());
      } catch (RuntimeException failure) {
        log.warn("Workflow {} in tenant {} could not advance ({})", item.getId(), item.getTenantId(),
            failure.getClass().getSimpleName());
      }
    }
    after = pending.size() < PAGE.getPageSize() ? 0 : pending.get(pending.size() - 1).getId();
  }
}
