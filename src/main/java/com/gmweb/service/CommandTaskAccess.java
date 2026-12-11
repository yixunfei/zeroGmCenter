package com.gmweb.service;

import com.gmweb.model.OperationTask;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.util.Objects;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

@Service
public class CommandTaskAccess {
  private final AuthorizationService authorization;

  public CommandTaskAccess(AuthorizationService authorization) {
    this.authorization = authorization;
  }

  public boolean covers(OperationTask task, String permission) {
    if (task.getCommandKey() == null || (TenantContext.gameId() != null && !Objects.equals(TenantContext.gameId(), task.getGameId()))
        || (TenantContext.environmentId() != null && !Objects.equals(TenantContext.environmentId(), task.getEnvironmentId()))
        || (TenantContext.zoneId() != null && !Objects.equals(TenantContext.zoneId(), task.getZoneId()))) return false;
    return authorization.hasResourcePermission(SecurityContextHolder.getContext().getAuthentication(), permission,
        task.getGameId(), task.getEnvironmentId(), task.getZoneId());
  }

  public OperationTask require(OperationTask task, String permission) {
    if (!covers(task, permission)) throw new AccessDeniedException("Missing command target permission");
    return task;
  }
}
