package com.gmweb.support;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.MfaStepUpPolicy;
import com.gmweb.security.TenantContext;
import com.gmweb.service.WorkflowService;
import com.gmweb.web.OperationConflictException;
import com.gmweb.web.OperationExceptionHandler;
import com.gmweb.web.WorkflowController;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Inherits the original ticket HTTP contract and adds actual frozen workflow associations. */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:support-workflows;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.worker.scheduling.enabled=false"})
class SupportTicketWorkflowTest extends SupportTicketHttpTest {
  @Autowired SupportTicketWorkflows reviews;
  @Autowired SupportTicketWorkflowController reviewController;
  @Autowired WorkflowController workflowController;
  @Autowired WorkflowService workflows;
  @Autowired TenantMemberRepository members;
  @Autowired MemberRoleAssignmentRepository assignments;
  @Autowired ResourceScopeRepository scopes;
  String workflowKey, reviewer;

  @BeforeEach void workflowFixture() {
    for (String permission : List.of("workflow:read", "workflow:execute", "workflow:approve")) grant(role, permission);
    workflowKey = actor + "-review"; reviewer = actor + "-reviewer";
    var user = new User(); user.setTenantId(tenant); user.setUsername(reviewer); user.setRole(actor); user.setPassword("unused"); users.saveAndFlush(user);
    workflows.define(workflowKey, 1, graph(), actor);
    mvc = MockMvcBuilders.standaloneSetup(controller, reviewController, workflowController)
        .setControllerAdvice(new OperationExceptionHandler()).build();
  }

  @Test void ticketStartsTenantFrozenReviewAndIndependentDecisionDoesNotResolveIt() throws Exception {
    String id = ticket();
    TenantContext.setGame(777L); TenantContext.setEnvironment(778L); TenantContext.setZone(779L);
    var result = reviews.start(id, form("0"), "workflow-start-001");
    var instance = workflows.get(Long.parseLong(result.link().workflow().id()));
    assertThat(instance.getGameId()).isNull(); assertThat(instance.getEnvironmentId()).isNull(); assertThat(instance.getZoneId()).isNull();
    assertThat(instance.getBusinessType()).isEqualTo("support-ticket-review"); assertThat(instance.getBusinessKey()).isEqualTo(id);
    assertThat(json.readTree(instance.getVariablesJson())).isEqualTo(json.valueToTree(Map.of("ticketId", id, "status", "OPEN", "hasOrder", false, "hasCommand", false)));
    assertThat(instance.getDefinitionVersion()).isEqualTo(1);
    workflows.define(workflowKey, 2, graph(), actor);
    assertThat(workflows.get(instance.getId()).getDefinitionVersion()).isEqualTo(1);
    TenantContext.setGame(null); TenantContext.setEnvironment(null); TenantContext.setZone(null);
    mvc.perform(post("/api/workflows/" + instance.getId() + "/approve").principal(authentication(actor))).andExpect(status().isBadRequest());
    var independent = authentication(reviewer);
    mvc.perform(post("/api/workflows/" + instance.getId() + "/approve").principal(independent)
        .requestAttr(MfaStepUpPolicy.class.getName() + ".verifiedAt", Instant.now().minusSeconds(600))).andExpect(status().isForbidden());
    mvc.perform(post("/api/workflows/" + instance.getId() + "/approve").principal(independent)).andExpect(status().isOk());
    authentication(actor);
    assertThat(reviews.list(id, "0", 20).items().get(0).workflow().status()).isEqualTo("SUCCEEDED");
    assertThat(service.detail(id).ticket().status()).isEqualTo("OPEN");
    assertThat(service.detail(id).ticket().version()).isEqualTo("1");
    assertThat(service.entries(id, "0", 20).items()).isEmpty();
  }

  @Test void activeMutexReplayAndTerminalReapplicationPreserveEveryAssociation() {
    String id = ticket(); var initial = reviews.start(id, form("0"), "workflow-start-001");
    assertThat(reviews.start(id, form("0"), "workflow-start-001").link().id()).isEqualTo(initial.link().id());
    assertThatThrownBy(() -> reviews.start(id, new SupportTicketRequests.Review("0", workflowKey, "1", "其他原因"), "workflow-start-001"))
        .isInstanceOf(OperationConflictException.class);
    assertThatThrownBy(() -> reviews.start(id, form("1"), "workflow-start-002")).hasMessageContaining("未结束");
    workflows.decide(Long.parseLong(initial.link().workflow().id()), false, reviewer);
    var next = reviews.start(id, form("1"), "workflow-start-002");
    assertThat(next.link().id()).isNotEqualTo(initial.link().id());
    assertThat(reviews.list(id, "0", 1).items()).hasSize(1);
    String cursor = reviews.list(id, "0", 1).nextAfter(); assertThat(cursor).isNotNull();
    assertThat(reviews.list(id, cursor, 1).items().get(0).workflow().status()).isEqualTo("REJECTED");
    assertThat(service.detail(id).ticket().version()).isEqualTo("2");
  }

  @Test void currentPermissionsCannotBeReplacedByReadSupportOrSelectedScope() {
    String id = ticket(); revoke("workflow:execute");
    assertThatThrownBy(() -> reviews.start(id, form("0"), "workflow-start-001")).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    grant(role, "workflow:execute");
    var support = new Role(); support.setRoleKey(actor + "-support"); support.setIdentityKey("global:" + support.getRoleKey()); support.setDisplayName(actor);
    support = roles.saveAndFlush(support); for (String key : List.of("support:read", "support:write")) grant(support.getId(), key);
    var member = new TenantMember(); member.setTenantId(tenant); member.setUserId(users.findByUsernameAndTenantId(actor, tenant).orElseThrow().getId()); member = members.saveAndFlush(member);
    var global = scopes.findByTenantIdAndScopeTypeAndScopeKeyAndEnabledTrue(tenant, "TENANT", "*").orElseGet(() -> scope("TENANT", "*"));
    var game = scope("GAME", Long.toString(System.nanoTime()));
    assignment(member, support.getId(), global); assignment(member, role, game); TenantContext.setGame(Long.parseLong(game.getScopeKey()));
    assertThat(service.detail(id).ticket().id()).isEqualTo(id);
    assertThatThrownBy(() -> reviews.start(id, form("0"), "workflow-start-001")).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(() -> reviews.options(id)).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_ticket_workflows", Integer.class)).isZero();
  }

  @Test void revokedWorkflowReadHidesSourceMetadataWithoutRemovingSupportHistory() throws Exception {
    String id = ticket(); var started = reviews.start(id, form("0"), "workflow-start-001"); revoke("workflow:read");
    var hidden = reviews.list(id, "0", 20).items().get(0);
    assertThat(hidden.available()).isFalse(); assertThat(hidden.workflow()).isNull(); assertThat(hidden.reason()).isEqualTo("请独立核对");
    var response = mvc.perform(get("/api/support-tickets/" + id + "/workflows")).andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString();
    assertThat(response).doesNotContain(workflowKey, "PENDING", "definitionVersion");
    assertThatThrownBy(() -> reviews.start(id, form("0"), "workflow-start-001")).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    grant(role, "workflow:read");
    assertThat(reviews.list(id, "0", 20).items().get(0).workflow().id()).isEqualTo(started.link().workflow().id());
    revoke("support:read"); assertThatThrownBy(() -> reviews.list(id, "0", 20)).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test void onlyCurrentSelectedHumanPathsCanStartAndGenericNamespaceCannotForgeLinks() {
    String id = ticket();
    workflows.define(actor + "-legacy", 1, Map.of("nodes", List.of(Map.of("key", "approval", "type", "APPROVAL"))), actor);
    workflows.define(actor + "-empty", 1, Map.of("runtime", "GRAPH", "nodes", List.of(
        Map.of("key", "start", "type", "START", "next", "end"), Map.of("key", "end", "type", "END"))), actor);
    workflows.define(actor + "-command", 1, Map.of("runtime", "GRAPH", "nodes", List.of(
        Map.of("key", "start", "type", "START", "next", "review"),
        Map.of("key", "review", "type", "APPROVAL", "next", "command"),
        Map.of("key", "command", "type", "COMMAND", "next", "end", "commandKey", "never-run", "commandVersion", 1, "inputs", Map.of()),
        Map.of("key", "end", "type", "END"))), actor);
    workflows.define(actor + "-conditional", 1, Map.of("runtime", "GRAPH", "nodes", List.of(
        Map.of("key", "start", "type", "START", "next", "condition"),
        Map.of("key", "condition", "type", "CONDITION", "next", Map.of("true", "review", "false", "end"),
            "condition", Map.of("field", "status", "operator", "EQ", "value", "IN_PROGRESS")),
        Map.of("key", "review", "type", "APPROVAL", "next", "end", "approvers", List.of(reviewer)), Map.of("key", "end", "type", "END"))), actor);
    assertThat(reviews.options(id)).extracting(WorkflowService.ReviewOption::key).contains(workflowKey).doesNotContain(actor + "-legacy", actor + "-empty");
    assertThat(reviews.options(id)).extracting(WorkflowService.ReviewOption::key).doesNotContain(actor + "-command", actor + "-conditional");
    assertThatThrownBy(() -> reviews.start(id, new SupportTicketRequests.Review("0", actor + "-empty", "1", "无人工"), "workflow-start-001"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> reviews.start(id, new SupportTicketRequests.Review("0", actor + "-command", "1", "不能附带命令"), "workflow-start-001"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> workflows.start(workflowKey, 1, "SUPPORT-TICKET-REVIEW", id, "ordinary-key", actor, null)).hasMessageContaining("Reserved");
    assertThatThrownBy(() -> workflows.start(workflowKey, 1, "ordinary", id, "support-ticket-review:forged", actor, null)).hasMessageContaining("Reserved");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_ticket_workflows", Integer.class)).isZero();
    service.change(id, new SupportTicketRequests.Change("0", "进入核对", "IN_PROGRESS"), "support-progress-001");
    assertThat(reviews.options(id)).extracting(WorkflowService.ReviewOption::key).contains(actor + "-conditional");
    assertThat(reviews.start(id, new SupportTicketRequests.Review("1", actor + "-conditional", "1", "当前路径核对"), "workflow-start-002")
        .link().workflow().status()).isEqualTo("PENDING");
  }

  @Test void staleResolvedAndStrictJsonRequestsLeaveNoOrphans() throws Exception {
    String id = ticket(); service.change(id, new SupportTicketRequests.Change("0", "已处理", "RESOLVED"), "support-resolve-001");
    assertThatThrownBy(() -> reviews.start(id, form("0"), "workflow-start-001")).hasMessageContaining("已更新");
    assertThatThrownBy(() -> reviews.start(id, form("1"), "workflow-start-001")).hasMessageContaining("重新打开");
    String endpoint = "/api/support-tickets/" + id + "/workflows";
    for (String body : List.of("{\"expectedVersion\":1,\"definitionKey\":\"x\",\"definitionVersion\":\"1\",\"reason\":\"x\"}",
        "{\"expectedVersion\":\"1\",\"definitionKey\":\"x\",\"definitionVersion\":\"1\",\"reason\":\"x\",\"actor\":\"spoofed\"}",
        "{\"expectedVersion\":\"1\",\"expectedVersion\":\"1\"}"))
      mvc.perform(post(endpoint).contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", "workflow-start-001").content(body)).andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_ticket_workflows", Integer.class)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM workflow_instances WHERE business_type='support-ticket-review' AND business_key=?", Integer.class, id)).isZero();
  }

  @Test void simultaneousRetriesAndNewRequestsHaveOneInstanceAndOneAudit() throws Exception {
    String id = ticket();
    var same = race(() -> reviews.start(id, form("0"), "workflow-race-0001"), () -> reviews.start(id, form("0"), "workflow-race-0001"));
    assertThat(((SupportTicketWorkflows.Changed) same.get(0)).link().id()).isEqualTo(((SupportTicketWorkflows.Changed) same.get(1)).link().id());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_ticket_workflows WHERE ticket_id=?", Integer.class, Long.parseLong(id))).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='SUPPORT_TICKET_WORKFLOW_STARTED' AND target=?", Integer.class, id)).isEqualTo(1);
    long workflow = Long.parseLong(((SupportTicketWorkflows.Changed) same.get(0)).link().workflow().id()); workflows.decide(workflow, true, reviewer);
    var different = race(() -> outcome(() -> reviews.start(id, form("1"), "workflow-race-0002")),
        () -> outcome(() -> reviews.start(id, form("1"), "workflow-race-0003")));
    assertThat(different.stream().filter(Objects::isNull).count()).isEqualTo(1);
    assertThat(different.stream().filter(OperationConflictException.class::isInstance).count()).isEqualTo(1);
    assertThat(service.detail(id).ticket().version()).isEqualTo("2");
  }

  @Test void finalAuditFailureRollsBackWorkflowOutboxAssociationAndTicketVersion() {
    String id = ticket(); long before = jdbc.queryForObject("SELECT COUNT(*) FROM workflow_instances", Long.class);
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT ck_support_workflow_audit CHECK(action <> 'SUPPORT_TICKET_WORKFLOW_STARTED')");
    try {
      assertThatThrownBy(() -> reviews.start(id, form("0"), "workflow-start-001")).isInstanceOf(RuntimeException.class);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM workflow_instances", Long.class)).isEqualTo(before);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_ticket_workflows", Integer.class)).isZero();
      assertThat(service.detail(id).ticket().version()).isEqualTo("0");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE aggregate_type='workflow' AND event_type='WORKFLOW_STARTED' AND aggregate_id NOT IN (SELECT CAST(id AS CHAR) FROM workflow_instances)", Integer.class)).isZero();
    } finally {
      jdbc.execute("ALTER TABLE audit_logs DROP " + (isMysql() ? "CHECK" : "CONSTRAINT") + " ck_support_workflow_audit");
    }
    assertThat(reviews.start(id, form("0"), "workflow-start-001").ticket().version()).isEqualTo("1");
  }

  @Test void foreignTenantAndUnknownTicketHaveTheSameControlledReadFailure() throws Exception {
    String id = ticket(); reviews.start(id, form("0"), "workflow-start-001");
    var foreign = new Tenant(); foreign.setTenantKey(actor); foreign.setName(actor); foreign = tenants.saveAndFlush(foreign);
    String foreignName = actor + "-foreign";
    var user = new User(); user.setTenantId(foreign.getId()); user.setUsername(foreignName); user.setRole(actor); user.setPassword("unused"); users.saveAndFlush(user);
    TenantContext.set(foreign.getId()); var auth = authentication(foreignName); auth.setDetails(foreign.getId());
    mvc.perform(get("/api/support-tickets/" + id + "/workflows")).andExpect(status().isBadRequest());
    mvc.perform(get("/api/support-tickets/9223372036854775807/workflows")).andExpect(status().isBadRequest());
    assertThatThrownBy(() -> reviews.start(id, form("0"), "workflow-start-001")).hasMessage("工单不存在");
  }

  private String ticket() { return service.create(new SupportTicketRequests.Create(Long.toString(player.getId()), null, null, "核对请求", "客服原始说明"), "ticket-workflow-001").ticket().id(); }
  private SupportTicketRequests.Review form(String version) { return new SupportTicketRequests.Review(version, workflowKey, "1", "请独立核对"); }
  private Map<String, Object> graph() {
    return Map.of("runtime", "GRAPH", "nodes", List.of(Map.of("key", "start", "type", "START", "next", "review"),
        Map.of("key", "review", "type", "APPROVAL", "next", "end", "approvers", List.of(reviewer), "approvalsRequired", 1), Map.of("key", "end", "type", "END")));
  }
  private void grant(long targetRole, String permission) { var value = new RolePermission(); value.setRoleId(targetRole); value.setPermissionId(permissions.findByPermissionKeyAndEnabledTrue(permission).orElseThrow().getId()); grants.saveAndFlush(value); }
  private void revoke(String permission) { jdbc.update("DELETE FROM role_permissions WHERE role_id=? AND permission_id=?", role, permissions.findByPermissionKeyAndEnabledTrue(permission).orElseThrow().getId()); }
  private UsernamePasswordAuthenticationToken authentication(String name) { var auth = new UsernamePasswordAuthenticationToken(name, "unused", List.of()); auth.setDetails(TenantContext.require()); SecurityContextHolder.getContext().setAuthentication(auth); return auth; }
  private ResourceScope scope(String type, String key) { var scope = new ResourceScope(); scope.setTenantId(tenant); scope.setScopeType(type); scope.setScopeKey(key); return scopes.saveAndFlush(scope); }
  private void assignment(TenantMember member, long targetRole, ResourceScope scope) { var a = new MemberRoleAssignment(); a.setTenantMemberId(member.getId()); a.setRoleId(targetRole); a.setScopeId(scope.getId()); assignments.saveAndFlush(a); }
  private boolean isMysql() { try (var connection = jdbc.getDataSource().getConnection()) { return connection.getMetaData().getDatabaseProductName().equals("MySQL"); } catch (java.sql.SQLException error) { throw new IllegalStateException(error); } }
  private static RuntimeException outcome(Callable<?> action) throws Exception { try { action.call(); return null; } catch (RuntimeException failure) { return failure; } }
  private List<Object> race(Callable<?> first, Callable<?> second) throws Exception {
    var pool = Executors.newFixedThreadPool(2); var ready = new CyclicBarrier(2); List<Future<Object>> futures = new ArrayList<>();
    try {
      for (var action : List.of(first, second)) futures.add(pool.submit(() -> {
        TenantContext.set(tenant); authentication(actor);
        try { ready.await(10, TimeUnit.SECONDS); return action.call(); } finally { TenantContext.clear(); SecurityContextHolder.clearContext(); }
      }));
      return Arrays.asList(futures.get(0).get(20, TimeUnit.SECONDS), futures.get(1).get(20, TimeUnit.SECONDS));
    } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue(); }
  }
}
