package com.gmweb.service;

import com.gmweb.security.TenantContext;
import org.springframework.security.authentication.*;
import org.springframework.security.core.*;
import org.springframework.security.core.context.SecurityContextHolder;

public record ScheduledUnknownResolveIdentity(long tenant, String operator) {
  public static ScheduledUnknownResolveIdentity current() {
    Authentication auth=SecurityContextHolder.getContext().getAuthentication();
    Long tenant=auth==null?null:exactTenant(auth.getDetails());
    if (auth==null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken
        || auth.getName()==null || auth.getName().isBlank() || auth.getName().length()>100
        || auth.getName().codePoints().anyMatch(Character::isISOControl)
        || tenant==null || tenant<=0
        || !java.util.Objects.equals(TenantContext.get(),tenant)) throw new BadCredentialsException("Authentication required");
    return new ScheduledUnknownResolveIdentity(tenant,auth.getName());
  }
  private static Long exactTenant(Object value) {
    if (!(value instanceof Number)) return null;
    try { return new java.math.BigDecimal(value.toString()).longValueExact(); }
    catch (NumberFormatException | ArithmeticException e) { return null; }
  }
  public void requireCurrent() {
    if (!equals(current())) throw new BadCredentialsException("Authentication required");
  }
}
