package com.gmweb.repo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.security.JwtService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportApprovalReadService;
import com.gmweb.service.ScheduledJobService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.context.WebApplicationContext;

@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ContextConfiguration(classes = LegacyApprovalReadTestConfig.class)
abstract class LegacyApprovalReadFixture {
  static final String PENDING = "/api/legacy-export-approvals/pending";
  static final String DETAIL = "/api/legacy-export-approvals/items/5";
  static final String SCHEDULE = "/api/scheduled-jobs/8/runs/11/export-approval";
  @Autowired WebApplicationContext context;
  @Autowired FilterChainProxy security;
  @Autowired JdbcTemplate jdbc;
  @Autowired JwtService jwt;
  @Autowired UserRepository users;
  @Autowired TenantRepository tenants;
  @Autowired RoleRepository roles;
  @Autowired RolePermissionRepository rolePermissions;
  @Autowired PermissionRepository permissions;
  @Autowired LegacyExportApprovalReadStore store;
  @Autowired LegacyExportApprovalReadService service;
  @Autowired ScheduledJobService scheduledJobs;
  @Autowired LegacyApprovalReadTestConfig.Grants grants;
  MockMvc mvc;
  ObjectMapper json = new ObjectMapper();
  User user;
  String token;

  @BeforeEach void fixture() throws Exception {
    mvc = webAppContextSetup(context).addFilters(security).build();
    reset(users, tenants, roles, rolePermissions, permissions, store, targetService(), scheduledJobs);
    grants.ids.clear();
    user = new User(); user.setId(7L); user.setUsername("alice"); user.setRole("OPERATOR"); user.setTenantId(41L);
    token = "Bearer " + jwt.issue(user);
    when(users.findByUsername("alice")).thenReturn(Optional.of(user));
    when(users.findByUsernameAndTenantId("alice", 41L)).thenReturn(Optional.of(user));
    when(tenants.findById(41L)).thenReturn(Optional.of(new Tenant()));
    Role role = new Role(); role.setId(10L); role.setRoleKey("OPERATOR");
    when(roles.findByRoleKeyAndTenantIdIsNull("OPERATOR")).thenReturn(Optional.of(role));
    when(rolePermissions.findByRoleId(10L)).thenAnswer(invocation -> grants.ids.stream().map(id -> {
      RolePermission grant = new RolePermission(); grant.setRoleId(10L); grant.setPermissionId(id); return grant;
    }).toList());
    Map<String, Long> keys = Map.of("export:approve", 1L, "export:request", 2L, "config:read", 3L);
    when(permissions.findByPermissionKeyAndEnabledTrue(anyString())).thenAnswer(invocation -> {
      Long id = keys.get(invocation.getArgument(0));
      if (id == null) return Optional.empty();
      Permission permission = new Permission(); permission.setId(id); return Optional.of(permission);
    });
    jdbc.execute("CREATE TABLE IF NOT EXISTS export_jobs (id BIGINT PRIMARY KEY,tenant_id BIGINT,requested_by VARCHAR(100),status VARCHAR(30),approval_state VARCHAR(30),created_at TIMESTAMP,approval_decided_at TIMESTAMP,approval_valid_until TIMESTAMP,query_json VARCHAR,object_key VARCHAR,download_token VARCHAR)");
    jdbc.execute("CREATE TABLE IF NOT EXISTS scheduled_jobs (id BIGINT PRIMARY KEY,tenant_id BIGINT,task_type VARCHAR(30))");
    jdbc.execute("CREATE TABLE IF NOT EXISTS scheduled_job_runs (id BIGINT PRIMARY KEY,tenant_id BIGINT,job_id BIGINT,status VARCHAR(30),related_entity_type VARCHAR(30),related_entity_id BIGINT)");
    jdbc.execute("CREATE TABLE IF NOT EXISTS audit_logs(id BIGINT PRIMARY KEY)");
    jdbc.update("DELETE FROM scheduled_job_runs"); jdbc.update("DELETE FROM scheduled_jobs");
    jdbc.update("DELETE FROM export_jobs"); jdbc.update("DELETE FROM audit_logs");
  }

  @AfterEach void cleanup() {
    try {
      assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
      assertThat(TenantContext.snapshot()).isEqualTo(new TenantContext.Snapshot(null, null, null, null, null, null));
    } finally { SecurityContextHolder.clearContext(); TenantContext.clear(); }
  }
  LegacyExportApprovalReadService targetService() throws Exception { return AopTestUtils.getUltimateTargetObject(service); }
  void export(long id, long tenant, String by, String status, String approval) {
    jdbc.update("INSERT INTO export_jobs VALUES(?,?,?,?,?,TIMESTAMP '2025-01-02 03:04:05',NULL,NULL,'secret-query','secret-object','secret-token')", id, tenant, by, status, approval);
  }
  void job(long id, long tenant) { jdbc.update("INSERT INTO scheduled_jobs VALUES(?,?,'EXPORT')", id, tenant); }
  void run(long id, long job, String status, long child) {
    jdbc.update("INSERT INTO scheduled_job_runs VALUES(?,41,?,?,'EXPORT',?)", id, job, status, child);
  }
  JsonNode body(MvcResult result) throws Exception { return json.readTree(result.getResponse().getContentAsString()); }
  static List<Object> snapshot(JdbcTemplate jdbc) {
    return List.of(jdbc.queryForList("SELECT * FROM export_jobs ORDER BY id"),
        jdbc.queryForList("SELECT * FROM scheduled_jobs ORDER BY id"),
        jdbc.queryForList("SELECT * FROM scheduled_job_runs ORDER BY id"),
        jdbc.queryForList("SELECT * FROM audit_logs ORDER BY id"));
  }
}
