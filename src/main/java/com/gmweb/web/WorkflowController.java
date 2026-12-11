package com.gmweb.web;

import com.gmweb.model.WorkflowDefinition;
import com.gmweb.model.WorkflowInstance;
import com.gmweb.model.WorkflowTask;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.MfaStepUpPolicy;
import com.gmweb.security.TenantContext;
import com.gmweb.service.WorkflowDefinitionService;
import com.gmweb.service.WorkflowService;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

/** Versioned visual workflow/approval API (roadmap 4.7 / WF-001). */
@RestController
@RequestMapping("/api/workflows")
public class WorkflowController {
  private final WorkflowService workflows;
  private final WorkflowDefinitionService workflowDefinitions;
  private final com.gmweb.service.OutboxService outbox;
  private final com.gmweb.service.LifecycleCommandService lifecycleCommands;
  private final AuthorizationService auth;
  private final MfaStepUpPolicy mfa;

  public WorkflowController(WorkflowService workflows, WorkflowDefinitionService workflowDefinitions,
      com.gmweb.service.OutboxService outbox, com.gmweb.service.LifecycleCommandService lifecycleCommands,
      AuthorizationService auth, MfaStepUpPolicy mfa) {
    this.workflows = workflows;
    this.workflowDefinitions = workflowDefinitions;
    this.outbox = outbox;
    this.lifecycleCommands = lifecycleCommands;
    this.auth = auth;
    this.mfa = mfa;
  }

  private void require(String permission) {
    auth.require(SecurityContextHolder.getContext().getAuthentication(), permission);
  }

  private String actor(Principal principal) {
    return principal == null ? "system" : principal.getName();
  }

  @GetMapping
  public ApiResponse<?> list(Principal principal) {
    require("workflow:read");
    return ApiResponse.ok(workflows.list().stream().filter(instance -> covers(instance, "workflow:read")).toList());
  }

  @GetMapping("/definitions")
  public ApiResponse<List<WorkflowDefinition>> definitions() {
    require("workflow:read");
    return ApiResponse.ok(workflowDefinitions.definitions());
  }

  @PostMapping("/definitions")
  public ApiResponse<?> define(@RequestParam String key, @RequestParam(defaultValue = "1") int version,
      @RequestBody Map<String, Object> body, Principal principal) {
    require("workflow:manage");
    return ApiResponse.ok(workflows.define(key, version, body, actor(principal)));
  }

  @GetMapping("/definitions/{key}/plan")
  public ApiResponse<Map<String, Object>> plan(@PathVariable String key, @RequestParam(defaultValue = "1") int version) {
    require("workflow:read");
    WorkflowDefinition definition = workflowDefinitions.definitions().stream()
        .filter(candidate -> candidate.getWorkflowKey().equals(key) && candidate.getVersion() == version)
        .findFirst().orElseThrow(() -> new IllegalArgumentException("Workflow definition not found"));
    return ApiResponse.ok(workflowDefinitions.plan(definition));
  }

  @PostMapping("/instances")
  public ApiResponse<?> start(@RequestParam String key, @RequestParam(defaultValue = "1") int version,
      @RequestParam String businessType, @RequestParam(required = false) String businessKey,
      @RequestHeader("Idempotency-Key") String idem, @RequestBody(required = false) Map<String, Object> variables,
      Principal principal) {
    require("workflow:execute");
    return ApiResponse.ok(workflows.start(key, version, businessType, businessKey, idem, actor(principal),
        com.gmweb.security.TenantContext.traceId(), variables == null ? Map.of() : variables));
  }

  @GetMapping("/{id}")
  public ApiResponse<?> get(@PathVariable long id, Principal principal) {
    require("workflow:read");
    return ApiResponse.ok(requireInstance(id, "workflow:read"));
  }

  @GetMapping("/{id}/tasks")
  public ApiResponse<?> tasks(@PathVariable long id, Principal principal) {
    require("workflow:read");
    requireInstance(id, "workflow:read");
    return ApiResponse.ok(workflows.taskList(id));
  }

  @GetMapping("/{id}/timeline")
  public ApiResponse<Map<String, Object>> timeline(@PathVariable long id, Principal principal) {
    require("workflow:read");
    requireInstance(id, "workflow:read");
    return ApiResponse.ok(workflowDefinitions.timeline(id));
  }

  @PostMapping("/{id}/approve")
  public ApiResponse<?> approve(@PathVariable long id,
      @RequestBody(required = false) Map<String, Object> body, Principal principal) {
    require("workflow:approve");
    requireInstance(id, "workflow:approve");
    mfa.requireRecent();
    return ApiResponse.ok(workflows.decide(id, true, actor(principal), body == null ? null : Objects.toString(body.get("reason"), null),
        body == null ? null : Objects.toString(body.get("proxyFor"), null),
        body == null ? null : Objects.toString(body.get("nodeKey"), null)));
  }

  @PostMapping("/{id}/reject")
  public ApiResponse<?> reject(@PathVariable long id,
      @RequestBody(required = false) Map<String, Object> body, Principal principal) {
    require("workflow:approve");
    requireInstance(id, "workflow:approve");
    return ApiResponse.ok(workflows.decide(id, false, actor(principal), body == null ? null : Objects.toString(body.get("reason"), null),
        null, body == null ? null : Objects.toString(body.get("nodeKey"), null)));
  }

  @PostMapping("/{id}/approvers")
  public ApiResponse<WorkflowTask> addApprover(@PathVariable long id, @RequestBody Map<String, Object> body,
      Principal principal) {
    require("workflow:manage");
    requireInstance(id, "workflow:manage");
    return ApiResponse.ok(workflows.addApprover(id, Objects.toString(body.get("nodeKey"), null),
        Objects.toString(body.get("approver"), null), actor(principal)));
  }

  @GetMapping("/outbox")
  public ApiResponse<?> outbox(Principal principal) {
    require("workflow:read");
    return ApiResponse.ok(outbox.list());
  }

  @GetMapping("/commands")
  public ApiResponse<?> commands(Principal principal) {
    require("workflow:read");
    return ApiResponse.ok(lifecycleCommands.list());
  }

  @GetMapping("/commands/{id}")
  public ApiResponse<?> command(@PathVariable long id, Principal principal) {
    require("workflow:read");
    return ApiResponse.ok(lifecycleCommands.get(id));
  }

  @PostMapping("/commands/{id}/retry")
  public ApiResponse<?> retry(@PathVariable long id, Principal principal) {
    require("workflow:manage");
    return ApiResponse.ok(lifecycleCommands.retry(id));
  }

  @PostMapping("/commands/{id}/manual-review")
  public ApiResponse<?> manualReview(@PathVariable long id, Principal principal) {
    require("workflow:manage");
    return ApiResponse.ok(lifecycleCommands.manualReview(id));
  }

  @PostMapping("/commands/{id}/compensate")
  public ApiResponse<?> compensate(@PathVariable long id, Principal principal) {
    require("workflow:manage");
    return ApiResponse.ok(lifecycleCommands.compensate(id));
  }

  private WorkflowInstance requireInstance(long id, String permission) {
    WorkflowInstance instance = workflows.get(id);
    if (!covers(instance, permission)) throw new AccessDeniedException("Workflow target is outside the assigned scope");
    return instance;
  }

  private boolean covers(WorkflowInstance instance, String permission) {
    if (!"GRAPH".equals(instance.getRuntimeMode())) return true;
    return (TenantContext.gameId() == null || TenantContext.gameId().equals(instance.getGameId()))
        && (TenantContext.environmentId() == null || TenantContext.environmentId().equals(instance.getEnvironmentId()))
        && (TenantContext.zoneId() == null || TenantContext.zoneId().equals(instance.getZoneId()))
        && auth.hasResourcePermission(SecurityContextHolder.getContext().getAuthentication(), permission,
            instance.getGameId(), instance.getEnvironmentId(), instance.getZoneId());
  }
}
