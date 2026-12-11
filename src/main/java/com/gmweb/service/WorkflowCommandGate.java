package com.gmweb.service;

import com.gmweb.model.OperationTask;
import com.gmweb.repo.WorkflowInstanceRepository;
import com.gmweb.repo.WorkflowTaskRepository;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Keeps a linked command from being executed after its workflow has lost authority. */
@Component
class WorkflowCommandGate {
  private final WorkflowTaskRepository tasks;
  private final WorkflowInstanceRepository instances;

  WorkflowCommandGate(WorkflowTaskRepository tasks, WorkflowInstanceRepository instances) {
    this.tasks = tasks;
    this.instances = instances;
  }

  void requireActive(OperationTask command) {
    tasks.findByTenantIdAndCommandTaskId(command.getTenantId(), command.getId()).ifPresent(link -> {
      var workflow = instances.findByTenantIdAndId(command.getTenantId(), link.getInstanceId()).orElseThrow(WorkflowCommandGate::unavailable);
      if (!"WAITING_COMMAND".equals(workflow.getStatus()) || !Objects.equals(workflow.getCurrentNode(), link.getNodeKey())
          || (workflow.getDeadlineAt() != null && !Instant.now().isBefore(workflow.getDeadlineAt()))) throw unavailable();
    });
  }

  private static OperationConflictException unavailable() {
    return new OperationConflictException("命令所属工作流已超期或不再等待该命令");
  }
}
