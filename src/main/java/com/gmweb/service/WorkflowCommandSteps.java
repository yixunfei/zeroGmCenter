package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.OperationTask;
import com.gmweb.model.User;
import com.gmweb.model.WorkflowInstance;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.security.TenantContext;
import com.gmweb.repo.UserRepository;
import com.gmweb.web.OperationConflictException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** Prepares and accepts a command through the existing command authorization and approval path. */
@Component
class WorkflowCommandSteps {
  record Plan(String commandKey, long commandVersion, Map<String, Object> payload, String destinationStamp, String requestKey) {}

  private final CommandEngineService commands;
  private final AuthorizationService authorization;
  private final ScopeContextService scopes;
  private final UserRepository users;
  private final ObjectMapper mapper;

  WorkflowCommandSteps(CommandEngineService commands, AuthorizationService authorization, ScopeContextService scopes,
      UserRepository users, ObjectMapper mapper) {
    this.commands = commands;
    this.authorization = authorization;
    this.scopes = scopes;
    this.users = users;
    this.mapper = mapper;
  }

  long requester(WorkflowInstance workflow) {
    var actor = SecurityContextHolder.getContext().getAuthentication();
    if (actor == null || !actor.getName().equals(workflow.getActor())) throw missingRequester();
    return users.findByUsernameAndTenantId(workflow.getActor(), workflow.getTenantId()).filter(User::isEnabled)
        .map(User::getId).orElseThrow(WorkflowCommandSteps::missingRequester);
  }

  Plan prepare(WorkflowInstance workflow, JsonNode node, JsonNode variables) {
    String commandKey = node.path("commandKey").textValue();
    long version = node.path("commandVersion").longValue();
    requireEligible(workflow, commandKey);
    Map<String, Object> payload = new LinkedHashMap<>();
    node.path("inputs").fields().forEachRemaining(binding -> {
      JsonNode value = variables.path(binding.getValue().textValue());
      if (value.isMissingNode()) throw new IllegalArgumentException("Workflow command input is missing");
      payload.put(binding.getKey(), mapper.convertValue(value, Object.class));
    });
    Map<String, Object> preview = commands.preview(commandKey, payload, version);
    if (!Boolean.TRUE.equals(preview.get("valid"))) throw new IllegalArgumentException("Workflow command preview failed");
    if (!(preview.get("destinationStamp") instanceof String stamp) || stamp.isBlank())
      throw new IllegalArgumentException("Workflow commands require a versioned destination");
    return new Plan(commandKey, version, payload, stamp, "workflow:" + UUID.randomUUID());
  }

  OperationTask submit(WorkflowInstance workflow, long requesterId, Plan plan) {
    boolean present = users.findByTenantIdAndId(workflow.getTenantId(), requesterId).filter(User::isEnabled)
        .filter(user -> user.getUsername().equals(workflow.getActor())).isPresent();
    if (!present) throw missingRequester();
    try (var ignored = new BackgroundExecutionContext(workflow.getTenantId(), workflow.getGameId(),
        workflow.getEnvironmentId(), workflow.getZoneId(), workflow.getActor())) {
      TenantContext.setTrace(workflow.getTraceId());
      requireEligible(workflow, plan.commandKey());
      return commands.submit(plan.commandKey(), plan.payload(), plan.requestKey(), true, workflow.getActor(), true,
          plan.commandVersion(), plan.destinationStamp());
    }
  }

  OperationTask command(long commandTaskId) {
    return commands.get(commandTaskId);
  }

  private void requireEligible(WorkflowInstance workflow, String commandKey) {
    if (!scopes.loadTenant(workflow.getTenantId()).acceptsWrites()) throw new AccessDeniedException("Tenant workflow writes are paused");
    if (workflow.getGameId() != null && !scopes.requireGame(workflow.getGameId()).isEnabled()) throw unavailableScope();
    if (workflow.getEnvironmentId() != null) {
      var environment = scopes.requireEnvironment(workflow.getEnvironmentId());
      if (!environment.isEnabled() || !"ACTIVE".equals(environment.getStatus())
          || !Objects.equals(environment.getGameId(), workflow.getGameId())) throw unavailableScope();
    }
    if (workflow.getZoneId() != null) {
      var zone = scopes.resolveZone(workflow.getTenantId(), workflow.getZoneId().toString());
      if (!zone.isEnabled() || !Objects.equals(zone.getGameId(), workflow.getGameId())
          || !Objects.equals(zone.getEnvironmentId(), workflow.getEnvironmentId())) throw unavailableScope();
    }
    requireScope(workflow, "workflow:execute");
    requireScope(workflow, "command:read");
    requireScope(workflow, "command:submit");
    String permission = commands.definition(commandKey).getRequiresPermission();
    if (permission != null && !permission.isBlank()) requireScope(workflow, permission);
  }

  private void requireScope(WorkflowInstance workflow, String permission) {
    if (!authorization.hasResourcePermission(SecurityContextHolder.getContext().getAuthentication(), permission,
        workflow.getGameId(), workflow.getEnvironmentId(), workflow.getZoneId()))
      throw new AccessDeniedException("Missing workflow command target permission");
  }

  private static OperationConflictException unavailableScope() {
    return new OperationConflictException("Workflow command target is no longer available");
  }

  private static AccessDeniedException missingRequester() {
    return new AccessDeniedException("Workflow command requester is unavailable");
  }
}
