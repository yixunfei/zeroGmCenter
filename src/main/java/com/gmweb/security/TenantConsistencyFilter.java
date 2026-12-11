package com.gmweb.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import com.gmweb.web.ApiErrorWriter;
import java.io.IOException;

/** Rejects a tenant header that attempts to override the tenant in the verified token. */
public class TenantConsistencyFilter extends OncePerRequestFilter {
  @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (LegacyManualResolveRequestMatcher.INSTANCE.matches(request) && auth!=null && auth.isAuthenticated()) {
      var identity=com.gmweb.service.ScheduledUnknownResolveIdentity.current();
      var values=java.util.Collections.list(request.getHeaders("X-Tenant")).stream().filter(v->!v.isBlank()).toList();
      if(values.size()>1 || values.size()==1 && !validTenant(values.get(0),identity.tenant())) {
        com.gmweb.web.ScheduledUnknownResolveErrorMapper.write(response,403,"FORBIDDEN","Permission denied");return;
      }
      chain.doFilter(request,response);return;
    }
    String header = request.getHeader("X-Tenant");
    if (auth != null && auth.isAuthenticated() && header != null && !header.isBlank()) {
      try { if (Long.parseLong(header) != TenantContext.require()) { ApiErrorWriter.write(response, 403, "FORBIDDEN", "Permission denied"); return; } }
      catch (NumberFormatException e) { ApiErrorWriter.write(response, 403, "FORBIDDEN", "Permission denied"); return; }
    }
    chain.doFilter(request, response);
  }
  private boolean validTenant(String value,long tenant) {
    if(!value.matches("[1-9][0-9]*")) return false;
    try { return Long.parseLong(value)==tenant; } catch(NumberFormatException e) { return false; }
  }

}
