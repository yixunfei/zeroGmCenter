package com.gmweb.service;

import com.gmweb.model.WorkflowInstance;
import com.gmweb.model.WorkflowTask;
import com.gmweb.security.AuthorizationService;
import java.time.Instant;
import java.util.List;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.stereotype.Component;

/** Callers own the tenant instance lock and the state/audit transaction. */
@Component
class WorkflowApprovalEscalation {
  private final AuthorizationService authorization;
  private final AuditService audit;

  WorkflowApprovalEscalation(AuthorizationService authorization, AuditService audit) {
    this.authorization = authorization;
    this.audit = audit;
  }

  void apply(WorkflowInstance instance, WorkflowTask task, Instant now) {
    Integer seconds = task.getEscalateAfterSeconds();
    if (!"GRAPH".equals(instance.getRuntimeMode()) || !"PENDING".equals(instance.getStatus())
        || !"APPROVAL".equals(task.getNodeType()) || !"PENDING".equals(task.getStatus())
        || !task.getNodeKey().equals(instance.getCurrentNode()) || task.getStartedAt() == null
        || task.getEscalatedAt() != null || seconds == null || seconds < 1 || task.getEscalateToRole() == null
        || task.getEscalateToRole().isBlank() || now.isBefore(task.getStartedAt().plusSeconds(seconds))) return;
    task.setStatus("ESCALATED");
    task.setEscalatedAt(now);
    task.setUpdatedAt(now);
    audit.record("workflow", "WORKFLOW_TASK_ESCALATED", instance.getId().toString(),
        "node=" + task.getNodeKey() + ";role=" + task.getEscalateToRole());
  }

  boolean roleCanApprove(WorkflowInstance instance, WorkflowTask task, String actor) {
    if (!"GRAPH".equals(instance.getRuntimeMode()) || !"ESCALATED".equals(task.getStatus())
        || task.getEscalatedAt() == null) return false;
    // This is a database lookup of the server-selected actor, not a token or permission grant.
    var identity = new UsernamePasswordAuthenticationToken(actor, null, List.of());
    identity.setDetails(instance.getTenantId());
    return authorization.hasResourceRolePermission(identity, task.getEscalateToRole(), "workflow:approve",
        instance.getGameId(), instance.getEnvironmentId(), instance.getZoneId());
  }
}
