package com.gmweb.config;

import com.gmweb.security.JwtAuthenticationFilter;
import com.gmweb.security.TenantConsistencyFilter;
import com.gmweb.security.LegacyApprovalReadFilterBoundary;
import com.gmweb.service.ScopeContextService;
import com.gmweb.web.ScopeResolutionFilter;
import com.gmweb.web.TraceIdFilter;
import com.gmweb.web.ApiErrorWriter;
import com.gmweb.web.LegacyExportApprovalReadErrorMapper;
import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.*;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {
  @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(); }

  private static AuthenticationEntryPoint entryPoint() { return (request, response, ex) -> writeSecurityError(request,response,401,"AUTH_UNAUTHORIZED","Authentication required"); }
  private static AccessDeniedHandler deniedHandler() { return (request, response, ex) -> writeSecurityError(request,response,403,"FORBIDDEN","Permission denied"); }

  private static void writeSecurityError(jakarta.servlet.http.HttpServletRequest request,jakarta.servlet.http.HttpServletResponse response,int status,String code,String message) throws java.io.IOException {
    if(com.gmweb.security.LegacyManualResolveRequestMatcher.INSTANCE.matches(request))
      com.gmweb.web.ScheduledUnknownResolveErrorMapper.write(response,status,code,message);
    else ApiErrorWriter.write(response,status,code,message);
  }

  @Bean
  SecurityFilterChain security(HttpSecurity http, JwtAuthenticationFilter jwt, TraceIdFilter traceId,
      ScopeContextService scopes, LegacyExportApprovalReadErrorMapper readErrors) throws Exception {
    return http.csrf(csrf -> csrf.disable())
        .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .exceptionHandling(errors -> errors.authenticationEntryPoint(entryPoint()).accessDeniedHandler(deniedHandler()))
        .authorizeHttpRequests(auth -> auth
            .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.FORWARD, DispatcherType.ASYNC).permitAll()
            .requestMatchers(HttpMethod.POST, "/api/auth/login", "/api/auth/refresh", "/api/auth/logout", "/api/auth/revoke").permitAll()
            .requestMatchers(HttpMethod.GET, "/api/auth/oidc/status").permitAll()
            .requestMatchers("/actuator/health", "/actuator/health/**", "/swagger-ui/**", "/v3/api-docs/**").permitAll()
            .requestMatchers("/api/users/**", "/api/admin/notifications/**", "/api/admin/tenants/**",
                "/api/admin/licensing/**").hasRole("ADMIN")
            .requestMatchers(HttpMethod.POST, "/api/operations/approvals").hasAnyRole("ADMIN", "OPERATOR")
            .requestMatchers(HttpMethod.POST, "/api/operations/approvals/*/approve", "/api/operations/approvals/*/reject")
                .hasAnyRole("ADMIN", "APPROVER")
            .requestMatchers("/api/operations/approvals/**").hasAnyRole("ADMIN", "OPERATOR", "APPROVER")
            .requestMatchers(HttpMethod.GET, "/api/operations/redeem-codes/**").hasAnyRole("ADMIN", "OPERATOR", "APPROVER")
            .requestMatchers("/api/operations/**").hasAnyRole("ADMIN", "OPERATOR")
            .requestMatchers("/api/modules/**", "/api/data-sources/**", "/api/sdk-integrations/**").hasAnyRole("ADMIN", "OPERATOR")
            .requestMatchers("/api/**", "/actuator/**").authenticated()
            .anyRequest().permitAll())
        .addFilterBefore(traceId, UsernamePasswordAuthenticationFilter.class)
        .addFilterBefore(jwt, UsernamePasswordAuthenticationFilter.class)
        .addFilterBefore(new LegacyApprovalReadFilterBoundary(readErrors), JwtAuthenticationFilter.class)
        .addFilterBefore(new com.gmweb.security.LegacyManualResolveFilterBoundary(new com.gmweb.web.ScheduledUnknownResolveErrorMapper()), JwtAuthenticationFilter.class)
        .addFilterAfter(new TenantConsistencyFilter(), JwtAuthenticationFilter.class)
        .addFilterAfter(new ScopeResolutionFilter(scopes), TenantConsistencyFilter.class)
        .build();
  }
}
