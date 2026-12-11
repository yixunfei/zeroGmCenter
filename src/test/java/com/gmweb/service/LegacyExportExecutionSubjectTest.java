package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.model.*;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.*;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import jakarta.persistence.EntityManagerFactory;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Real approval, RBAC relations and worker, with the object store observed at its boundary. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:execution-subject-d01;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
    "spring.datasource.username=sa", "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=none",
    "app.data-platform.worker.enabled=false", "app.scheduler.enabled=false",
    "app.scheduler.recovery.enabled=false", "app.platform.worker.fixed-delay-ms=3600000",
    "spring.task.scheduling.enabled=false"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportExecutionSubjectTest {
  @Autowired ExportJobService service;
  @Autowired CommandWorker worker;
  @Autowired AuthorizationService authorization;
  @Autowired QueryDefinitionRepository definitions;
  @Autowired ExportJobRepository jobs;
  @SpyBean ExportJobApprovalStore approvalStore;
  @Autowired EntityManagerFactory entityManagerFactory;
  @Autowired UserRepository users;
  @Autowired TenantMemberRepository members;
  @Autowired JdbcTemplate jdbc;
  @Autowired ScheduledJobRepository scheduledJobs;
  @Autowired ScheduledJobRunRepository scheduledRuns;
  @Autowired ScheduledRunProtocol protocol;
  @Autowired LegacyExportArtifactFactory artifactFactory;
  @Autowired LegacyExportArtifactCompletionService completion;
  @SpyBean QueryEngineService queries;
  @SpyBean ExportQuotaService quotas;
  @SpyBean LegacyExportExecutionSubjectService subject;
  @SpyBean LegacyExportFailureService failureWriter;
  @MockBean ObjectStore objects;
  @MockBean MetricsService metrics;
  @MockBean UnifiedTaskWorker unifiedTaskWorker;
  @MockBean MailScheduler mailScheduler;
  @MockBean OutboxWorker outboxWorker;

  long gameA, gameB, memberId, roleId, assignmentA;
  String username, queryKey, suffix;

  @BeforeEach
  void setup() {
    suffix = UUID.randomUUID().toString();
    username = "subject-" + suffix;
    queryKey = "subject-query-" + suffix;
    TenantContext.clear();
    TenantContext.set(1L);
    TenantContext.setActor(username);
    var auth = new UsernamePasswordAuthenticationToken(username, null, List.of());
    auth.setDetails(1L);
    SecurityContextHolder.getContext().setAuthentication(auth);
    User user = new User();
    user.setUsername(username);
    user.setPassword("fixture");
    user.setRole("ADMIN");
    user = users.saveAndFlush(user);
    TenantMember member = new TenantMember();
    member.setTenantId(1L);
    member.setUserId(user.getId());
    memberId = members.saveAndFlush(member).getId();
    jdbc.update("INSERT INTO roles(role_key,identity_key,tenant_id,display_name) VALUES('SUBJECT',?,1,'Subject')", suffix);
    roleId = jdbc.queryForObject("SELECT id FROM roles WHERE identity_key=?", Long.class, suffix);
    jdbc.update("INSERT INTO role_permissions(role_id,permission_id) SELECT ?,id FROM permissions WHERE permission_key='export:request'", roleId);
    gameA = game("a-" + suffix);
    gameB = game("b-" + suffix);
    assignmentA = assign("GAME", Long.toString(gameA), roleId);
    assign("GAME", Long.toString(gameB), roleId);
    QueryDefinition definition = new QueryDefinition();
    definition.setTenantId(1L);
    definition.setQueryKey(queryKey);
    definition.setName(queryKey);
    definition.setSourceKind("JPA");
    definition.setSourceRef("audit-logs");
    definition.setDefinitionJson("{\"fields\":[\"action\"]}");
    definition.setStatus("PUBLISHED");
    definition.setExportAllowed(true);
    definitions.saveAndFlush(definition);
  }

  @AfterEach
  void cleanup() {
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  @Test
  void revokedAWhileBStillGrantsPermissionMustStopBeforeQuery() {
    TenantContext.setGame(gameA);
    jdbc.update("INSERT INTO field_policies(tenant_id,resource_kind,field_name,enabled,masked,mask_pattern) VALUES(1,'audit-logs','action',TRUE,TRUE,'FULL')");
    ExportJob job = service.request(queryKey, Map.of(), "CSV", username);
    assertThat(job.getStatus()).isEqualTo(ExportJob.PENDING_APPROVAL);
    ExportJob approved = service.approve(job.getId(), true, "approver");
    ScheduledJob parent = new ScheduledJob();
    parent.setTenantId(1L); parent.setJobKey("parent-" + suffix); parent.setName("parent");
    parent.setTaskType("EXPORT"); parent.setTargetRef(queryKey); parent.setCronExpression("0 0 * * * *");
    parent = scheduledJobs.saveAndFlush(parent);
    ScheduledJobRun run = new ScheduledJobRun();
    run.setTenantId(1L); run.setJobId(parent.getId()); run.setIdempotencyKey("run-" + suffix);
    run.setStatus("SUBMITTED"); run.setRelatedEntityType("EXPORT"); run.setRelatedEntityId(job.getId());
    run = scheduledRuns.saveAndFlush(run);
    jdbc.update("UPDATE member_role_assignments SET enabled=FALSE WHERE id=?", assignmentA);
    assertThat(authorization.has(SecurityContextHolder.getContext().getAuthentication(), "export:request")).isTrue();
    TenantContext.setGame(901L);
    TenantContext.setEnvironment(902L);
    TenantContext.setZone(903L);
    TenantContext.setTrace("outer-trace");
    TenantContext.setActor("outer-actor");
    var snapshot = TenantContext.snapshot();
    var security = SecurityContextHolder.getContext();
    clearInvocations(queries, quotas, objects, approvalStore);
    assertThat(worker.processOnce()).isEqualTo(1);
    verify(approvalStore).claim(1L, job.getId());
    ExportJob result = jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow();
    assertThat(TenantContext.snapshot()).isEqualTo(snapshot);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
    assertThat(result.getStatus()).isEqualTo(ExportJob.FAILED);
    assertThat(result.getFailureReason()).isEqualTo("EXPORT_SUBJECT_NOT_AUTHORIZED");
    assertThat(result.getApprovalState()).isEqualTo("APPROVED");
    assertThat(result.getApprovedBy()).isEqualTo(approved.getApprovedBy());
    assertThat(result.getApprovalDecidedAt()).isEqualTo(approved.getApprovalDecidedAt());
    assertThat(result.getApprovalValidUntil()).isEqualTo(approved.getApprovalValidUntil());
    verify(queries, never()).runResolved(any(), anyLong(), any(), any());
    verify(quotas, never()).reserve(anyInt());
    verify(objects, never()).put(anyString(), any(), anyString());
    assertThat(result.getArtifactFactsId()).isNull();
    assertThat(worker.processOnce()).isZero();
    assertThat(service.run(job.getId()).getFailureReason()).isEqualTo("EXPORT_SUBJECT_NOT_AUTHORIZED");
    protocol.settleFromChild(1L, run.getId(), "fixture");
    assertThat(scheduledRuns.findById(run.getId()).orElseThrow().getStatus()).isEqualTo("FAILED");
    jdbc.update("UPDATE member_role_assignments SET enabled=TRUE WHERE id=?", assignmentA);
    clearInvocations(queries, quotas, objects);
    ExportJob completed = service.run(job.getId());
    assertThat(completed.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(completed.getArtifactFactsId()).isNotNull();
    verify(queries).runResolved(any(), anyLong(), any(), any());
    verify(quotas).reserve(anyInt());
    ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
    verify(objects).put(anyString(), bytes.capture(), anyString());
    assertThat(new String(bytes.getValue(), StandardCharsets.UTF_8)).contains("[REDACTED]");
    protocol.settleFromChild(1L, run.getId(), "fixture");
    assertThat(scheduledRuns.findById(run.getId()).orElseThrow().getStatus()).isEqualTo("FAILED");
    assertThat(TenantContext.snapshot()).isEqualTo(snapshot);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
    // A separate accepted job exercises the successful control through the same worker entry.
    TenantContext.setActor(username);
    TenantContext.setEnvironment(null);
    TenantContext.setZone(null);
    ExportJob workerControl = accepted();
    clearInvocations(queries, quotas, objects, approvalStore);
    assertThat(worker.processOnce()).isEqualTo(1);
    verify(approvalStore).claim(1L, workerControl.getId());
    ExportJob workerCompleted = jobs.findByTenantIdAndId(1L, workerControl.getId()).orElseThrow();
    assertThat(workerCompleted.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(workerCompleted.getArtifactFactsId()).isNotNull();
    verify(queries).runResolved(any(), anyLong(), any(), any());
    verify(quotas).reserve(anyInt());
    ArgumentCaptor<byte[]> workerBytes = ArgumentCaptor.forClass(byte[].class);
    verify(objects).put(anyString(), workerBytes.capture(), anyString());
    assertThat(new String(workerBytes.getValue(), StandardCharsets.UTF_8)).contains("[REDACTED]");
  }

  @Test
  void sameAssignmentMemberParentAndNullRulesAreEnforced() {
    assertThat(review(gameA, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.ALLOWED);
    assertThat(review(null, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    jdbc.update("INSERT INTO member_role_assignments(tenant_member_id,role_id,scope_id) SELECT ?,?,id FROM resource_scopes WHERE tenant_id=1 AND scope_type='TENANT' AND scope_key='*'", memberId, roleId);
    assertThat(review(null, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.ALLOWED);
    jdbc.update("DELETE FROM member_role_assignments WHERE tenant_member_id=? AND scope_id IN (SELECT id FROM resource_scopes WHERE tenant_id=1 AND scope_type='TENANT' AND scope_key='*')", memberId);
    jdbc.update("INSERT INTO roles(role_key,identity_key,tenant_id,display_name) VALUES('NO_GRANT',?,1,'No grant')", "no-" + suffix);
    long otherRole = jdbc.queryForObject("SELECT id FROM roles WHERE identity_key=?", Long.class, "no-" + suffix);
    jdbc.update("UPDATE member_role_assignments SET role_id=? WHERE id=?", otherRole, assignmentA);
    assertThat(authorization.has(SecurityContextHolder.getContext().getAuthentication(), "export:request")).isTrue();
    assertThat(review(gameA, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    jdbc.update("UPDATE member_role_assignments SET role_id=? WHERE id=?", roleId, assignmentA);
    jdbc.update("UPDATE resource_scopes SET scope_type='game' WHERE id=(SELECT scope_id FROM member_role_assignments WHERE id=?)", assignmentA);
    assertThat(review(gameA, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    jdbc.update("UPDATE resource_scopes SET scope_type='GAME',scope_key=? WHERE id=(SELECT scope_id FROM member_role_assignments WHERE id=?)", "0" + gameA, assignmentA);
    assertThat(review(gameA, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    jdbc.update("UPDATE resource_scopes SET scope_key=? WHERE id=(SELECT scope_id FROM member_role_assignments WHERE id=?)", Long.toString(gameA), assignmentA);
    jdbc.update("UPDATE tenant_members SET enabled=FALSE WHERE id=?", memberId);
    assertThat(authorization.has(SecurityContextHolder.getContext().getAuthentication(), "export:request")).isTrue();
    assertThat(review(gameA, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    TenantMember ormMember = members.findById(memberId).orElseThrow();
    ormMember.setEnabled(true);
    ormMember.setExpiresAt(Instant.now().minusSeconds(60));
    members.saveAndFlush(ormMember);
    assertThat(members.findById(memberId).orElseThrow().isActiveAt(Instant.now())).isFalse();
    assertThat(review(gameA, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    ormMember.setExpiresAt(null);
    ormMember.setOffboardedAt(Instant.now());
    members.saveAndFlush(ormMember);
    assertThat(review(gameA, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    ormMember.setOffboardedAt(null);
    ormMember.setExpiresAt(Instant.now().plusSeconds(120));
    members.saveAndFlush(ormMember);
    assertThat(review(gameA, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.ALLOWED);
    ormMember.setExpiresAt(Instant.now().minusSeconds(120));
    members.saveAndFlush(ormMember);
    assertThat(review(gameA, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    ormMember.setExpiresAt(null);
    members.saveAndFlush(ormMember);
    jdbc.update("INSERT INTO game_environments(tenant_id,game_id,environment_key,name,stage,status,enabled) VALUES(1,?,?,?,'DEV','ACTIVE',TRUE)", gameB, suffix, suffix);
    long env = jdbc.queryForObject("SELECT id FROM game_environments WHERE tenant_id=1 AND environment_key=?", Long.class, suffix);
    assertThat(review(gameA, env, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    jdbc.update("UPDATE game_environments SET game_id=?,enabled=FALSE WHERE id=?", gameA, env);
    assertThat(review(gameA, env, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    jdbc.update("UPDATE game_environments SET enabled=TRUE WHERE id=?", env);
    assertThat(review(gameA, env, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.ALLOWED);
    jdbc.update("INSERT INTO zone(tenant_id,name,game_id,environment_id,status,enabled) VALUES(1,?,?,?,'OFFLINE',TRUE)", "zone-" + suffix, gameA, env);
    long zone = jdbc.queryForObject("SELECT id FROM zone WHERE name=?", Long.class, "zone-" + suffix);
    assertThat(review(null, null, zone)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    assign("ZONE", Long.toString(zone), roleId);
    assertThat(review(null, null, zone)).isEqualTo(LegacyExportExecutionSubjectService.Decision.ALLOWED);
    jdbc.update("UPDATE zone SET game_id=? WHERE id=?", gameB, zone);
    assertThat(review(null, null, zone)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    jdbc.update("DELETE FROM tenant_members WHERE id=?", memberId);
    assertThat(authorization.has(SecurityContextHolder.getContext().getAuthentication(), "export:request")).isTrue();
    assertThat(review(gameA, null, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
  }

  @Test
  void strictJsonAndIdentityCannotBecomeWildcard() {
    for (String bad : List.of("0", "-1", "1.0", "1e0", "true", "[]", "{}", "\"01\"", "\"+1\"", "\" 1\"", "9223372036854775808", "\"9223372036854775808\"")) {
      assertThatThrownBy(() -> subject.parse("{\"_gameId\":" + bad + "}"))
          .isInstanceOf(LegacyExportExecutionSubjectService.InvalidSubject.class);
    }
    assertThatThrownBy(() -> subject.parse("{\"_gameId\":1,\"_gameId\":2}"))
        .isInstanceOf(LegacyExportExecutionSubjectService.InvalidSubject.class);
    assertThat(subject.parse("{\"_gameId\":null,\"_environmentId\":\"123\"}").scope())
        .isEqualTo(new LegacyArtifactScope(null, 123L, null));
    TenantContext.setGame(gameA);
    var scope = new LegacyArtifactScope(gameA, null, null);
    var auth = SecurityContextHolder.getContext().getAuthentication();
    assertThat(subject.review(1L, username, scope, auth)).isEqualTo(LegacyExportExecutionSubjectService.Decision.ALLOWED);
    assertThat(subject.review(1L, username, scope, null)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    assertThat(subject.review(1L, username, scope, new UsernamePasswordAuthenticationToken(username, null))).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    assertThat(subject.review(2L, username, scope, auth)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    var wrongTenant = new UsernamePasswordAuthenticationToken(username, null, List.of()); wrongTenant.setDetails(2L);
    assertThat(subject.review(1L, username, scope, wrongTenant)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    TenantContext.setActor("system");
    var system = new UsernamePasswordAuthenticationToken("system", null, List.of()); system.setDetails(1L);
    assertThat(subject.review(1L, "system", scope, system)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
    assertThat(subject.review(1L, "anonymous", scope, system)).isEqualTo(LegacyExportExecutionSubjectService.Decision.DENIED);
  }

  @Test
  void totalRevocationAndMalformedPersistedScopeUseFixedWorkerRejection() {
    ExportJob job = accepted();
    jdbc.update("UPDATE member_role_assignments SET enabled=FALSE WHERE tenant_member_id=?", memberId);
    TenantContext.setActor("outer"); TenantContext.setTrace("outer-trace");
    var before = TenantContext.snapshot();
    var security = SecurityContextHolder.getContext();
    clearInvocations(queries, quotas, objects);
    assertThat(worker.processOnce()).isEqualTo(1);
    assertThat(jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow().getFailureReason())
        .isEqualTo("EXPORT_SUBJECT_NOT_AUTHORIZED");
    assertThat(TenantContext.snapshot()).isEqualTo(before);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
    TenantContext.setActor(username);
    ExportJob malformed = accepted();
    jdbc.update("UPDATE export_jobs SET query_json=? WHERE id=?",
        "{\"_gameId\":1e0,\"_exportFields\":[\"action\"],\"_sourceRef\":\"audit-logs\"}", malformed.getId());
    assertThat(worker.processOnce()).isEqualTo(1);
    assertThat(jobs.findByTenantIdAndId(1L, malformed.getId()).orElseThrow().getFailureReason())
        .isEqualTo("EXPORT_SUBJECT_NOT_AUTHORIZED");
    verify(queries, never()).runResolved(any(), anyLong(), any(), any());
    verify(quotas, never()).reserve(anyInt());
    verify(objects, never()).put(anyString(), any(), anyString());
  }

  @Test
  void expiredApprovalDoesNotEnterSubjectReview() {
    ExportJob job = accepted();
    jdbc.update("""
        UPDATE export_jobs SET approval_valid_until=TIMESTAMPADD(SECOND, -60, CURRENT_TIMESTAMP(6))
        WHERE id=?
        """, job.getId());
    clearInvocations(subject);
    assertThat(worker.processOnce()).isEqualTo(1);
    ExportJob result = jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow();
    assertThat(result.getStatus()).isEqualTo("REJECTED");
    assertThat(result.getApprovalState()).isEqualTo("EXPIRED");
    verify(subject, never()).review(any(), any(), any(), any());
  }

  @Test
  void claimReadsTheCurrentPersistedScope() {
    ExportJob job = accepted();
    jdbc.update("UPDATE member_role_assignments SET enabled=FALSE WHERE tenant_member_id=? AND id<>?", memberId, assignmentA);
    doAnswer(invocation -> {
      int changed = (Integer) invocation.callRealMethod();
      if (changed == 1) jdbc.update("UPDATE export_jobs SET query_json=? WHERE id=?",
          "{\"_gameId\":" + gameB + ",\"_exportFields\":[\"action\"],\"_sourceRef\":\"audit-logs\"}", job.getId());
      return changed;
    }).when(approvalStore).claim(eq(1L), eq(job.getId()));
    clearInvocations(queries, quotas, objects);
    assertThat(worker.processOnce()).isEqualTo(1);
    ExportJob result = jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow();
    assertThat(result.getFailureReason()).isEqualTo("EXPORT_SUBJECT_NOT_AUTHORIZED");
    verify(queries, never()).runResolved(any(), anyLong(), any(), any());
    verify(quotas, never()).reserve(anyInt());
    verify(objects, never()).put(anyString(), any(), anyString());
  }

  @Test
  void repositoryFailureHasFixedReasonAndNoSensitiveAuditOrSideEffects() {
    ExportJob job = accepted();
    JdbcTemplate broken = mock(JdbcTemplate.class, invocation -> { throw new org.springframework.dao.DataAccessResourceFailureException("sql secret-token subject-user"); });
    doAnswer(invocation -> new LegacyExportExecutionSubjectService(broken, entityManagerFactory).review(
        invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3)))
        .when(subject).review(any(), any(), any(), any());
    clearInvocations(queries, quotas, objects);
    assertThat(worker.processOnce()).isEqualTo(1);
    ExportJob result = jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow();
    assertThat(result.getFailureReason()).isEqualTo("EXPORT_SUBJECT_REVIEW_UNAVAILABLE");
    verify(queries, never()).runResolved(any(), anyLong(), any(), any());
    verify(quotas, never()).reserve(anyInt());
    verify(objects, never()).put(anyString(), any(), anyString());
    var audits = jdbc.queryForList("SELECT operator,target,detail,game_id,environment_id,trace_id FROM audit_logs WHERE action='EXPORT_FAILED' AND target=?", "export-job:" + job.getId());
    assertThat(audits).hasSize(1);
    assertThat(audits.get(0).toString()).contains("export-worker", "EXPORT_SUBJECT_REVIEW_UNAVAILABLE")
        .doesNotContain(username, "secret-token", "subject-user", queryKey);
    assertThat(audits.get(0).get("GAME_ID")).isNull();
    assertThat(audits.get(0).get("ENVIRONMENT_ID")).isNull();
    assertThat(audits.get(0).get("TRACE_ID")).isNull();
  }

  @Test
  void failureCasZeroLeavesCompletedWinnerAndNoRejectionAudit() {
    ExportJob job = accepted();
    jdbc.update("UPDATE member_role_assignments SET enabled=FALSE WHERE id=?", assignmentA);
    doAnswer(invocation -> {
      ExportJob running = jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow();
      QueryDefinition definition = definitions.findByTenantIdAndQueryKey(1L, queryKey).orElseThrow();
      var rule = new ExportColumnRule("action", ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT);
      var draft = artifactFactory.capture(running, ResolvedDefinition.of(definition),
          ExportProjectionPlan.of(1, List.of(rule)), List.of("action"), Map.of(), Map.of(),
          new LegacyExportArtifactFacts.ArtifactScope(new LegacyArtifactScope(gameA, null, null), null, null, null),
          "winner-object", "winner-mark", new byte[] {1}, 1);
      completion.complete(1L, job.getId(), draft, "winner-token");
      return invocation.callRealMethod();
    }).when(failureWriter).markFailed(eq(1L), eq(job.getId()), anyString());
    clearInvocations(metrics);
    assertThat(worker.processOnce()).isEqualTo(1);
    ExportJob winner = jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow();
    assertThat(winner.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(winner.getObjectKey()).isEqualTo("winner-object");
    assertThat(winner.getDownloadToken()).isEqualTo("winner-token");
    assertThat(winner.getArtifactFactsId()).isNotNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='EXPORT_FAILED' AND target=?", Long.class, "export-job:" + job.getId())).isZero();
    verify(metrics, never()).recordExport(eq(false), any());
  }

  @Test
  void failedFailureWriteDoesNotPretendJobWasFailed() {
    ExportJob job = accepted();
    jdbc.update("UPDATE member_role_assignments SET enabled=FALSE WHERE id=?", assignmentA);
    doThrow(new org.springframework.dao.DataAccessResourceFailureException("sensitive failure"))
        .when(failureWriter).markFailed(eq(1L), eq(job.getId()), anyString());
    clearInvocations(queries, quotas, objects, metrics);
    var before = TenantContext.snapshot();
    var security = SecurityContextHolder.getContext();
    assertThatThrownBy(() -> service.run(job.getId())).isInstanceOf(IllegalStateException.class)
        .hasMessage("EXPORT_SUBJECT_REVIEW_UNAVAILABLE").hasNoCause();
    assertThat(jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow().getStatus()).isEqualTo("RUNNING");
    assertThat(TenantContext.snapshot()).isEqualTo(before);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
    verify(queries, never()).runResolved(any(), anyLong(), any(), any());
    verify(quotas, never()).reserve(anyInt());
    verify(objects, never()).put(anyString(), any(), anyString());
    verify(metrics, never()).recordExport(eq(false), any());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='EXPORT_FAILED' AND target=?", Long.class, "export-job:" + job.getId())).isZero();
  }

  ExportJob accepted() {
    TenantContext.setGame(gameA);
    ExportJob job = service.request(queryKey, Map.of(), "CSV", username);
    service.approve(job.getId(), true, "approver");
    return job;
  }

  LegacyExportExecutionSubjectService.Decision review(Long game, Long env, Long zone) {
    TenantContext.setGame(game); TenantContext.setEnvironment(env); TenantContext.setZone(zone);
    return subject.review(1L, username, new LegacyArtifactScope(game, env, zone),
        SecurityContextHolder.getContext().getAuthentication());
  }

  long game(String key) {
    jdbc.update("INSERT INTO games(tenant_id,game_key,name,platforms,status,enabled) VALUES(1,?,?,'PC','ACTIVE',TRUE)", key, key);
    return jdbc.queryForObject("SELECT id FROM games WHERE tenant_id=1 AND game_key=?", Long.class, key);
  }

  long assign(String type, String key, long role) {
    jdbc.update("INSERT INTO resource_scopes(tenant_id,scope_type,scope_key) VALUES(1,?,?)", type, key);
    long scope = jdbc.queryForObject("SELECT id FROM resource_scopes WHERE tenant_id=1 AND scope_type=? AND scope_key=?", Long.class, type, key);
    jdbc.update("INSERT INTO member_role_assignments(tenant_member_id,role_id,scope_id) VALUES(?,?,?)", memberId, role, scope);
    return jdbc.queryForObject("SELECT id FROM member_role_assignments WHERE tenant_member_id=? AND role_id=? AND scope_id=?", Long.class, memberId, role, scope);
  }
}
