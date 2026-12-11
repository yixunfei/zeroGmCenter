package com.gmweb.service;

import com.gmweb.model.ScheduledJob;
import com.gmweb.security.AuthorizationService;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** Revalidates persisted scope and current permissions before a scheduled action is dispatched. */
@Component
public class ScheduledExecutionPolicy {
  private final ScopeContextService scopes;
  private final AuthorizationService authorization;

  public ScheduledExecutionPolicy(ScopeContextService scopes, AuthorizationService authorization) {
    this.scopes = scopes;
    this.authorization = authorization;
  }

  public void validateScope(ScheduledJob job) {
    if (job.getGameId() != null) scopes.requireGame(job.getGameId());
    if (job.getEnvironmentId() != null)
      scopes.requireEnvironmentAccess(job.getTenantId(), job.getGameId(), job.getEnvironmentId());
  }

  public void requireExecution(ScheduledJob job) {
    validateScope(job);
    if (!scopes.loadTenant(job.getTenantId()).acceptsWrites())
      throw new org.springframework.security.access.AccessDeniedException(
          "Tenant does not allow scheduled writes");
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    authorization.require(authentication, "config:write");
    authorization.require(
        authentication,
        switch (job.getTaskType()) {
          case "COMMAND" -> "command:submit";
          case "EXPORT" -> "export:request";
          default -> "query:read";
        });
  }
}
