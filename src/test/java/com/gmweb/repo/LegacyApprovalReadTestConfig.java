package com.gmweb.repo;

import static org.mockito.Mockito.*;

import com.gmweb.config.SecurityConfig;
import com.gmweb.openapiimport.OpenApiImportErrorAdvice;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.JwtAuthenticationFilter;
import com.gmweb.security.JwtService;
import com.gmweb.service.LegacyExportApprovalReadService;
import com.gmweb.service.ScopeContextService;
import com.gmweb.service.ScheduledJobService;
import com.gmweb.web.*;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

@TestConfiguration
@EnableWebMvc
@EnableWebSecurity
@EnableTransactionManagement
@Import({SecurityConfig.class, LegacyApprovalReadJsonConfig.class})
public class LegacyApprovalReadTestConfig implements WebMvcConfigurer {
  @Override public void configureMessageConverters(List<HttpMessageConverter<?>> converters) {
    converters.add(new MappingJackson2HttpMessageConverter(new ObjectMapper().findAndRegisterModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)));
  }
  public static final class Grants { public final Set<Long> ids = new HashSet<>(); }
  @Bean public Grants grants() { return new Grants(); }
  @Bean public DataSource dataSource() {
    return new DriverManagerDataSource("jdbc:h2:mem:httpRead" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
  }
  @Bean public JdbcTemplate jdbc(DataSource source) { return new JdbcTemplate(source); }
  @Bean public PlatformTransactionManager transactionManager(DataSource source) { return new DataSourceTransactionManager(source); }
  @Bean public UserRepository users() { return mock(UserRepository.class); }
  @Bean public TenantRepository tenants() { return mock(TenantRepository.class); }
  @Bean public GameRepository games() { return mock(GameRepository.class); }
  @Bean public GameEnvironmentRepository environments() { return mock(GameEnvironmentRepository.class); }
  @Bean public ZoneRepository zones() { return mock(ZoneRepository.class); }
  @Bean public TenantMemberRepository members() { return mock(TenantMemberRepository.class); }
  @Bean public MemberRoleAssignmentRepository assignments() { return mock(MemberRoleAssignmentRepository.class); }
  @Bean public RoleRepository roles() { return mock(RoleRepository.class); }
  @Bean public RolePermissionRepository rolePermissions() { return mock(RolePermissionRepository.class); }
  @Bean public PermissionRepository permissions() { return mock(PermissionRepository.class); }
  @Bean public ResourceScopeRepository scopes() { return mock(ResourceScopeRepository.class); }
  @Bean public AuthorizationService authorization(UserRepository users, TenantMemberRepository members,
      MemberRoleAssignmentRepository assignments, RoleRepository roles, RolePermissionRepository rolePermissions,
      PermissionRepository permissions, ResourceScopeRepository scopes) {
    return new AuthorizationService(users, members, assignments, roles, rolePermissions, permissions, scopes);
  }
  @Bean public ScopeContextService scopeContext(GameRepository games, GameEnvironmentRepository environments,
      TenantRepository tenants, ZoneRepository zones) { return new ScopeContextService(games, environments, tenants, zones); }
  @Bean public JwtService jwt() { return new JwtService("test-only-secret-32-characters-long-1234", 900000); }
  @Bean public JwtAuthenticationFilter jwtFilter(JwtService jwt, UserRepository users) {
    return new JwtAuthenticationFilter(jwt, users, org.mockito.Mockito.mock(com.gmweb.service.MfaService.class),
        org.mockito.Mockito.mock(com.gmweb.service.OidcAccountLinks.class));
  }
  @Bean public TraceIdFilter trace() { return new TraceIdFilter(); }
  @Bean public LegacyExportApprovalReadErrorMapper readErrors() { return new LegacyExportApprovalReadErrorMapper(); }
  @Bean public LegacyExportApprovalReadStore readStore(JdbcTemplate jdbc) { return spy(new LegacyExportApprovalReadStore(jdbc, false)); }
  @Bean public LegacyExportApprovalReadService readService(LegacyExportApprovalReadStore store, AuthorizationService authorization) {
    return spy(new LegacyExportApprovalReadService(store, authorization,
        Clock.fixed(Instant.parse("2026-02-03T04:05:06Z"), ZoneOffset.UTC)));
  }
  @Bean public LegacyExportApprovalReadController readController(LegacyExportApprovalReadService service, LegacyExportApprovalReadErrorMapper errors) {
    return new LegacyExportApprovalReadController(service, errors);
  }
  @Bean public LegacyScheduledExportApprovalReadController scheduleController(LegacyExportApprovalReadService service, LegacyExportApprovalReadErrorMapper errors) {
    return new LegacyScheduledExportApprovalReadController(service, errors);
  }
  @Bean public OperationExceptionHandler operationExceptionHandler() { return new OperationExceptionHandler(); }
  @Bean public OpenApiImportErrorAdvice openApiImportErrorAdvice() { return new OpenApiImportErrorAdvice(); }
  @Bean public ScheduledJobService scheduledJobs() { return mock(ScheduledJobService.class); }
  @Bean public ScheduledJobController scheduledJobController(ScheduledJobService jobs, AuthorizationService authorization) {
    return new ScheduledJobController(jobs, authorization);
  }
}
