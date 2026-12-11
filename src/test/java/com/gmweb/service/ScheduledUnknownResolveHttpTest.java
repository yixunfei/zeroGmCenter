package com.gmweb.service;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
@SpringBootTest(properties={"app.scheduler.enabled=false","app.scheduler.recovery.enabled=false"})
@AutoConfigureMockMvc
class ScheduledUnknownResolveHttpTest {
  @Autowired MockMvc mvc; @org.springframework.boot.test.mock.mockito.SpyBean UserRepository users;
  @Autowired ScheduledJobRepository jobs; @Autowired ScheduledJobRunRepository runs; @Autowired ExportJobRepository children;
  @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
  @org.springframework.boot.test.mock.mockito.SpyBean ScheduledUnknownResolveStore store; @Autowired RoleRepository roles;
  @Autowired PermissionRepository permissions; @Autowired RolePermissionRepository grants;
  @Autowired TenantRepository tenants; @Autowired JwtService jwt; @Autowired ObjectMapper json;
  @Test void realRbacRevocationStrictInputAndAuthenticationPrecedence() throws Exception {
    long tenant=tenants.findByTenantKey("default").orElseThrow().getId();
    Role role=new Role();role.setRoleKey("manual-d01-"+UUID.randomUUID().toString().substring(0,8));role.setIdentityKey(role.getRoleKey());role.setDisplayName("manual test");role=roles.saveAndFlush(role);
    User user=new User();user.setTenantId(tenant);user.setUsername(role.getRoleKey());user.setPassword("unused-test-hash");user.setRole(role.getRoleKey());user=users.saveAndFlush(user);
    RolePermission grant=new RolePermission();grant.setRoleId(role.getId());grant.setPermissionId(permissions.findByPermissionKeyAndEnabledTrue("config:write").orElseThrow().getId());
    String token="Bearer "+jwt.issue(user);
    try {
      String bad="/api/scheduled-jobs/runs/bad/resolve";
      assertThat(mvc.perform(post(bad).content("{")).andReturn().getResponse().getStatus()).isEqualTo(401);
      assertThat(mvc.perform(post(bad).header("Authorization",token).content("{")).andReturn().getResponse().getStatus()).isEqualTo(403);
      grant=grants.saveAndFlush(grant);
      var invalid=mvc.perform(post(bad).header("Authorization",token).content("{")).andReturn().getResponse();
      assertThat(invalid.getStatus()).isEqualTo(400);assertThat(json.readTree(invalid.getContentAsString()).at("/error/fields/reason").asText()).isEqualTo("INVALID_RUN_ID");
      var duplicate=mvc.perform(post("/api/scheduled-jobs/runs/1/resolve").header("Authorization",token).contentType("application/json").content("{\"reason\":1,\"reason\":2}")).andReturn().getResponse();
      assertThat(duplicate.getStatus()).isEqualTo(400);assertThat(json.readTree(duplicate.getContentAsString()).at("/error/fields/reason").asText()).isEqualTo("DUPLICATE_FIELD");
      assertThat(mvc.perform(post(bad).header("Authorization",token).header("X-Tenant",Long.toString(tenant),Long.toString(tenant))).andReturn().getResponse().getStatus()).isEqualTo(403);
      ScheduledJob job=new ScheduledJob();job.setTenantId(tenant);job.setJobKey(UUID.randomUUID().toString());job.setName("manual");job.setTaskType("EXPORT");job.setTargetRef("unused");job.setCronExpression("0 0 9 * * *");job=jobs.saveAndFlush(job);
      ExportJob child=new ExportJob();child.setTenantId(tenant);child.setQueryKey("manual");child.setStatus("SUCCEEDED");child.setApprovalState("APPROVED");child=children.saveAndFlush(child);
      ScheduledJobRun run=new ScheduledJobRun();run.setTenantId(tenant);run.setJobId(job.getId());run.setIdempotencyKey(UUID.randomUUID().toString());run.setStatus("UNKNOWN");run.setRelatedEntityType("EXPORT");run.setRelatedEntityId(child.getId());run=runs.saveAndFlush(run);
      Tenant foreignTenant=new Tenant();foreignTenant.setTenantKey("manual-d01-"+UUID.randomUUID());foreignTenant.setName("manual foreign");foreignTenant=tenants.saveAndFlush(foreignTenant);
      try {
        String payload="{\"fencingToken\":1,\"outcome\":\"SUCCEEDED\",\"reason\":\"checked child\"}";
        for(RuntimeException injected:List.of(new IllegalArgumentException("private-program"),new IllegalStateException("private-program"),new org.springframework.dao.DataAccessResourceFailureException("private-store"))){
          org.mockito.Mockito.doThrow(injected).when(store).parent(tenant,run.getId(),false);
          try{var failure=mvc.perform(post("/api/scheduled-jobs/runs/"+run.getId()+"/resolve").header("Authorization",token).contentType("application/json").content(payload)).andReturn().getResponse();assertThat(failure.getStatus()).isEqualTo(injected instanceof org.springframework.dao.DataAccessException?503:500);assertThat(failure.getContentAsString()).doesNotContain("private-program","private-store");}
          finally{org.mockito.Mockito.reset(store);}
        }
        var casRows=new java.util.concurrent.atomic.AtomicInteger(-1);
        org.mockito.Mockito.doAnswer(invocation->{int rows=(int)invocation.callRealMethod();casRows.set(rows);return rows;})
            .when(store).resolveExport(org.mockito.ArgumentMatchers.eq(tenant),org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.eq("SUCCEEDED"),org.mockito.ArgumentMatchers.any());
        try{
          jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT manual_http_reject CHECK (NOT (tenant_id="+tenant+" AND target='scheduled-job-run:"+run.getId()+"' AND action='SCHED_MANUAL_RESOLVE'))");var rejected=mvc.perform(post("/api/scheduled-jobs/runs/"+run.getId()+"/resolve").header("Authorization",token).contentType("application/json").content(payload)).andReturn().getResponse();assertThat(rejected.getStatus()).isEqualTo(503);assertThat(casRows.get()).isEqualTo(1);assertThat(runs.findById(run.getId()).orElseThrow().getStatus()).isEqualTo("UNKNOWN");assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE target=?",Integer.class,"scheduled-job-run:"+run.getId())).isZero();}
        finally{jdbc.execute("ALTER TABLE audit_logs DROP CONSTRAINT IF EXISTS manual_http_reject");org.mockito.Mockito.reset(store);}
        assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.table_constraints WHERE constraint_name='MANUAL_HTTP_REJECT'",Integer.class)).isZero();
        var response=mvc.perform(post("/api/scheduled-jobs/runs/"+run.getId()+"/resolve").header("Authorization",token).contentType("application/json").content(payload)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);var data=json.readTree(response.getContentAsString()).path("data");
        List<String> keys=new ArrayList<>();data.fieldNames().forEachRemaining(keys::add);assertThat(keys).containsExactlyInAnyOrder("runId","status","finishedAt");assertThat(data.path("finishedAt").asText()).endsWith("Z");
        var absent=mvc.perform(post("/api/scheduled-jobs/runs/9223372036854775807/resolve").header("Authorization",token).contentType("application/json").content(payload)).andReturn().getResponse();assertThat(absent.getStatus()).isEqualTo(404);
        jdbc.update("UPDATE scheduled_job_runs SET tenant_id=? WHERE id=?",foreignTenant.getId(),run.getId());
        var foreign=mvc.perform(post("/api/scheduled-jobs/runs/"+run.getId()+"/resolve").header("Authorization",token).contentType("application/json").content(payload)).andReturn().getResponse();assertThat(foreign.getStatus()).isEqualTo(404);
        assertThat(json.readTree(foreign.getContentAsString()).path("error")).isEqualTo(json.readTree(absent.getContentAsString()).path("error"));
      } finally {jdbc.update("DELETE FROM audit_logs WHERE tenant_id=? AND target=?",tenant,"scheduled-job-run:"+run.getId());runs.deleteById(run.getId());children.deleteById(child.getId());jobs.deleteById(job.getId());tenants.deleteById(foreignTenant.getId());}
      org.mockito.Mockito.doThrow(new org.springframework.dao.DataAccessResourceFailureException("private-user-db")).when(users).findByUsername(user.getUsername());
      try {var failure=mvc.perform(post(bad).header("Authorization",token).content("{")).andReturn().getResponse();assertThat(failure.getStatus()).isEqualTo(503);assertThat(failure.getContentAsString()).doesNotContain("private-user-db");assertThat(json.readTree(failure.getContentAsString()).has("data")).isFalse();assertThat(json.readTree(failure.getContentAsString()).path("traceId").asText()).isNotBlank();}
      finally {org.mockito.Mockito.reset(users);}
      grants.deleteById(grant.getId());grant=null;
      assertThat(mvc.perform(post(bad).header("Authorization",token).content("{")).andReturn().getResponse().getStatus()).isEqualTo(403);
      assertThat(TenantContext.get()).isNull();assertThat(org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()).isNull();
    } finally { if(grant!=null && grant.getId()!=null) grants.deleteById(grant.getId());users.deleteById(user.getId());roles.deleteById(role.getId()); }
  }
}
