package com.gmweb.security;

import java.util.List;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

/** Installs an isolated job identity and restores the caller even when execution fails. */
public final class BackgroundExecutionContext implements AutoCloseable {
  private final TenantContext.Snapshot previousTenant = TenantContext.snapshot();
  private final SecurityContext previousSecurity = SecurityContextHolder.getContext();

  public BackgroundExecutionContext(Long tenant, Long game, Long environment, String actor) {
    this(tenant, game, environment, null, actor);
  }

  public BackgroundExecutionContext(Long tenant, Long game, Long environment, Long zone, String actor) {
    TenantContext.clear();
    TenantContext.set(tenant);
    TenantContext.setGame(game);
    TenantContext.setEnvironment(environment);
    TenantContext.setZone(zone);
    TenantContext.setActor(actor);
    SecurityContext context = SecurityContextHolder.createEmptyContext();
    if (actor != null && !actor.isBlank()) {
      var authentication = new UsernamePasswordAuthenticationToken(actor, null, List.of());
      authentication.setDetails(tenant);
      context.setAuthentication(authentication);
    }
    SecurityContextHolder.setContext(context);
  }

  @Override
  public void close() {
    previousTenant.restore();
    SecurityContextHolder.setContext(previousSecurity);
  }
}
