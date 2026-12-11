package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.gmweb.security.TenantContext;
import com.gmweb.model.*;
import com.gmweb.security.MfaStepUpPolicy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:workflow-escalation;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.worker.scheduling.enabled=false"})
class WorkflowApprovalEscalationTest extends WorkflowEscalationFixture {
  @Test void publishedGraphAllowsAnAssignedEscalationPolicy() {
    TenantContext.set(1L);
    String key = prefix + "-definition";
    var definition = workflows.define(key, 1, graph(approval(1)), owner.getUsername());
    assertThat(definition.getStatus()).isEqualTo("PUBLISHED");
    assertThat(definitions.plan(definition).toString()).contains("escalateAfterSeconds=60", leadRole.getRoleKey(), primary.getUsername());
  }

  @Test void incompleteUnsafeAndUnassignedEscalationPoliciesCannotPublish() {
    for (Object invalid : List.of(0, -1, 2_592_001, "60", 0.5, true)) {
      var node = approval(1); node.put("escalateAfterSeconds", invalid);
      assertThatThrownBy(() -> start(graph(node))).isInstanceOf(IllegalArgumentException.class);
    }
    for (String invalid : List.of("", " ", "role with space", "x".repeat(81), "role\n")) {
      var node = approval(1); node.put("escalateToRole", invalid);
      assertThatThrownBy(() -> start(graph(node))).isInstanceOf(IllegalArgumentException.class);
    }
    var noRole = approval(1); noRole.remove("escalateToRole");
    assertThatThrownBy(() -> start(graph(noRole))).isInstanceOf(IllegalArgumentException.class);
    var noInterval = approval(1); noInterval.remove("escalateAfterSeconds");
    assertThatThrownBy(() -> start(graph(noInterval))).isInstanceOf(IllegalArgumentException.class);
    var noAssignment = approval(1); noAssignment.remove("approvers");
    assertThatThrownBy(() -> start(graph(noAssignment))).hasMessageContaining("initial approval assignment");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM workflow_definitions WHERE workflow_key LIKE ?", Integer.class, prefix + "%")).isZero();
  }

  @Test void escalationClockStartsAtActivationAndIncludesTheExactBoundary() {
    var first = approval(1); first.put("next", "later");
    var later = approval(1); later.put("key", "later");
    var instance = start(Map.of("runtime", "GRAPH", "nodes", List.of(
        Map.of("key", "start", "type", "START", "next", "review"), first, later, Map.of("key", "end", "type", "END"))));
    var task = active(instance.getId());
    task.setCreatedAt(task.getStartedAt().minusSeconds(3600)); tasks.saveAndFlush(task);
    Instant boundary = task.getStartedAt().plusSeconds(60);
    applyAt(instance.getId(), "review", boundary.minusMillis(1));
    assertThat(active(instance.getId()).getEscalatedAt()).isNull();
    applyAt(instance.getId(), "later", boundary.plusSeconds(3600));
    assertThat(workflows.taskList(instance.getId()).stream().filter(t -> t.getNodeKey().equals("later")).findFirst().orElseThrow().getStatus()).isEqualTo("WAITING");
    applyAt(instance.getId(), "review", boundary);
    assertThat(active(instance.getId()).getEscalatedAt()).isEqualTo(boundary);
    assertThat(audits(instance.getId(), "WORKFLOW_TASK_ESCALATED")).isOne();
    workflows.decide(instance.getId(), true, primary.getUsername(), null, null, "review");
    assertThat(active(instance.getId()).getNodeKey()).isEqualTo("later");
    assertThat(active(instance.getId()).getEscalatedAt()).isNull();
    worker.poll();
    assertThat(active(instance.getId()).getStatus()).isEqualTo("PENDING");
  }

  @Test void subsecondActivationNeverQualifiesBeforeConfiguredDelay() {
    long id = start(graph(approval(1))).getId();
    Instant activation = Instant.parse("2030-02-03T04:05:06.275000Z");
    var task = active(id); task.setStartedAt(activation); tasks.saveAndFlush(task);
    applyAt(id, "review", activation.plusSeconds(60).minusMillis(1));
    assertThat(active(id).getEscalatedAt()).as("No role path one millisecond before the actual activation deadline").isNull();
    assertThat(active(id).getStartedAt()).isEqualTo(activation);
    applyAt(id, "review", activation.plusSeconds(60));
    assertThat(active(id).getEscalatedAt()).isEqualTo(activation.plusSeconds(60));
    var instance = workflows.get(id);
    Instant deadline = activation.plusSeconds(120).plusMillis(450);
    instance.setDeadlineAt(deadline); instances.saveAndFlush(instance);
    assertThat(workflows.get(id).getDeadlineAt()).as("Hard deadline must not round to a later second").isEqualTo(deadline);
  }

  @Test void workerEscalatesOnceAndRetainsOriginalVotesAndAssignments() {
    long id = start(graph(approval(2))).getId();
    assertThatThrownBy(() -> workflows.decide(id, true, lead.getUsername())).isInstanceOf(AccessDeniedException.class);
    workflows.decide(id, true, primary.getUsername());
    age(id, 65); worker.poll(); worker.poll();
    assertThat(active(id).getStatus()).isEqualTo("ESCALATED");
    assertThat(active(id).getApprovalsReceived()).isOne();
    assertThat(active(id).getApproversJson()).contains(primary.getUsername(), peer.getUsername()).doesNotContain(lead.getUsername());
    assertThat(audits(id, "WORKFLOW_TASK_ESCALATED")).isOne();
    workflows.decide(id, true, primary.getUsername());
    assertThat(active(id).getApprovalsReceived()).isOne();
    assertThat(workflows.decide(id, true, lead.getUsername()).getStatus()).isEqualTo("SUCCEEDED");
    assertThat(audits(id, "WORKFLOW_APPROVAL_RECORDED")).isEqualTo(2);
  }

  @Test void rolePermissionAndTargetScopeMustBelongToTheSameAssignment() {
    long id = start(graph(approval(1))).getId(); age(id, 65); workflows.reconcileProgress(id);
    long permission = permissions.findByPermissionKeyAndEnabledTrue("workflow:approve").orElseThrow().getId();
    jdbc.update("DELETE FROM role_permissions WHERE role_id=? AND permission_id=?", leadRole.getId(), permission);
    var unrelated = role("unrelated", true);
    var other = new MemberRoleAssignment(); other.setTenantMemberId(leadMember.getId()); other.setRoleId(unrelated.getId()); other.setScopeId(scope.getId());
    assignments.saveAndFlush(other);
    denied(id);
    grant(leadRole, "workflow:approve"); leadAssignment.setScopeId(otherScope.getId()); assignments.saveAndFlush(leadAssignment); denied(id);
    leadAssignment.setScopeId(scope.getId()); assignments.saveAndFlush(leadAssignment);
    assertThat(workflows.decide(id, true, lead.getUsername()).getStatus()).isEqualTo("SUCCEEDED");
  }

  @Test void disabledExpiredOffboardedAndRevokedRelationshipsDenyTheRolePath() {
    long id = start(graph(approval(1))).getId(); age(id, 65); workflows.reconcileProgress(id);
    leadMember.setExpiresAt(Instant.now().minusSeconds(60)); members.saveAndFlush(leadMember); denied(id);
    leadMember.setExpiresAt(null); leadMember.setOffboardedAt(Instant.now()); members.saveAndFlush(leadMember); denied(id);
    leadMember.setOffboardedAt(null); leadMember.setEnabled(false); members.saveAndFlush(leadMember); denied(id);
    leadMember.setEnabled(true); members.saveAndFlush(leadMember);
    leadAssignment.setEnabled(false); assignments.saveAndFlush(leadAssignment); denied(id);
    leadAssignment.setEnabled(true); assignments.saveAndFlush(leadAssignment);
    leadRole.setEnabled(false); roles.saveAndFlush(leadRole); denied(id); leadRole.setEnabled(true); roles.saveAndFlush(leadRole);
    scope.setEnabled(false); scopes.saveAndFlush(scope); denied(id); scope.setEnabled(true); scopes.saveAndFlush(scope);
    lead.setEnabled(false); users.saveAndFlush(lead); denied(id); lead.setEnabled(true); users.saveAndFlush(lead);
    assertThat(workflows.decide(id, true, lead.getUsername()).getStatus()).isEqualTo("SUCCEEDED");
  }

  @Test void foreignRoleScopeAndLegacyUserRoleAreNotEscalationGrants() {
    long id = start(graph(approval(1))).getId(); age(id, 65); workflows.reconcileProgress(id);
    var tenant = new Tenant(); tenant.setTenantKey(prefix); tenant.setName(prefix); tenant = tenants.saveAndFlush(tenant);
    leadRole.setTenantId(tenant.getId()); roles.saveAndFlush(leadRole); denied(id);
    leadRole.setTenantId(1L); roles.saveAndFlush(leadRole);
    scope.setTenantId(tenant.getId()); scopes.saveAndFlush(scope); denied(id);
    scope.setTenantId(1L); scopes.saveAndFlush(scope);
    assignments.deleteById(leadAssignment.getId()); members.deleteById(leadMember.getId());
    var global = new Role(); global.setRoleKey(prefix + "-legacy"); global.setIdentityKey("global:" + global.getRoleKey()); global.setDisplayName(prefix);
    global = roles.saveAndFlush(global); grant(global, "workflow:approve");
    lead.setRole(global.getRoleKey()); users.saveAndFlush(lead);
    var task = active(id); task.setEscalateToRole(global.getRoleKey()); tasks.saveAndFlush(task); denied(id);
    assertThat(audits(id, "WORKFLOW_APPROVAL_RECORDED")).isZero();
  }

  @Test void hardDeadlineWinsAndFrozenDefinitionChangesCannotEscalate() {
    var node = approval(1); node.put("maxExecutionSeconds", 1);
    long expired = start(graph(node)).getId(); age(expired, 65); workflows.reconcileProgress(expired);
    assertThat(workflows.get(expired).getStatus()).isEqualTo("EXPIRED");
    assertThat(audits(expired, "WORKFLOW_TASK_ESCALATED")).isZero();
    long id = start(graph(approval(1))).getId(); age(id, 65);
    var row = definitionRows.findById(workflows.get(id).getDefinitionId()).orElseThrow();
    row.setDefinitionJson(row.getDefinitionJson().replace("60", "61")); definitionRows.saveAndFlush(row);
    assertThatThrownBy(() -> workflows.reconcileProgress(id)).hasMessageContaining("definition changed");
    assertThat(active(id).getStatus()).isEqualTo("PENDING");
    assertThat(audits(id, "WORKFLOW_TASK_ESCALATED")).isZero();
  }

  @Test void simultaneousWorkersAndDuplicateVotesHaveOneEscalationAndOneVote() throws Exception {
    long id = start(graph(approval(2))).getId(); age(id, 65);
    race(() -> workflows.reconcileProgress(id), () -> workflows.decide(id, true, lead.getUsername()),
        () -> workflows.decide(id, true, lead.getUsername()));
    assertThat(active(id).getApprovalsReceived()).isOne();
    assertThat(audits(id, "WORKFLOW_TASK_ESCALATED")).isOne();
    assertThat(audits(id, "WORKFLOW_APPROVAL_RECORDED")).isOne();
    assertThat(workflows.decide(id, true, primary.getUsername()).getStatus()).isEqualTo("SUCCEEDED");
  }

  @Test void auditFailureRollsBackStateAndEscalationCanRetry() throws Exception {
    long id = start(graph(approval(1))).getId(); age(id, 65);
    String constraint = prefix.replace('-', '_');
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT " + constraint
        + " CHECK (action <> 'WORKFLOW_TASK_ESCALATED' OR target <> '" + id + "')");
    try {
      assertThatThrownBy(() -> workflows.reconcileProgress(id)).isInstanceOf(RuntimeException.class);
      assertThat(active(id).getStatus()).isEqualTo("PENDING");
      assertThat(active(id).getEscalatedAt()).isNull(); assertThat(audits(id, "WORKFLOW_TASK_ESCALATED")).isZero();
    } finally {
      boolean mysql; try (var connection = jdbc.getDataSource().getConnection()) { mysql = connection.getMetaData().getDatabaseProductName().equals("MySQL"); }
      jdbc.execute("ALTER TABLE audit_logs DROP " + (mysql ? "CHECK " : "CONSTRAINT ") + constraint);
    }
    workflows.reconcileProgress(id);
    assertThat(active(id).getStatus()).isEqualTo("ESCALATED");
    assertThat(audits(id, "WORKFLOW_TASK_ESCALATED")).isOne();
  }

  @Test void httpKeepsSelfScopePermissionAndMfaGuards() throws Exception {
    long id = start(graph(approval(1))).getId(); age(id, 65);
    var self = authenticate(owner);
    mvc.perform(post("/api/workflows/" + id + "/approve").principal(self)).andExpect(status().isBadRequest());
    var reader = authenticate(viewer);
    mvc.perform(get("/api/workflows/" + id + "/tasks").principal(reader)).andExpect(status().isOk());
    mvc.perform(post("/api/workflows/" + id + "/approve").principal(reader)).andExpect(status().isForbidden());
    var manager = authenticate(lead);
    mvc.perform(post("/api/workflows/" + id + "/approve").principal(manager)
        .requestAttr(MfaStepUpPolicy.class.getName() + ".verifiedAt", Instant.now().minusSeconds(600))).andExpect(status().isForbidden());
    TenantContext.setGame(Long.parseLong(otherScope.getScopeKey()));
    mvc.perform(post("/api/workflows/" + id + "/approve").principal(manager)).andExpect(status().isForbidden());
    TenantContext.setGame(game.getId());
    assertThat(audits(id, "WORKFLOW_APPROVAL_RECORDED")).isZero();
    mvc.perform(post("/api/workflows/" + id + "/approve").principal(manager)
        .requestAttr(MfaStepUpPolicy.class.getName() + ".verifiedAt", Instant.now())).andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
    assertThat(audits(id, "WORKFLOW_TASK_ESCALATED")).isOne();
  }

  @Test void originalTeamAssignmentAndLegacyRuntimeStayIndependent() {
    var team = new Team(); team.setTenantId(1L); team.setTeamKey(prefix); team.setName(prefix);
    team = jdbcTeam(team);
    var node = approval(2); node.put("assigneeTeamId", team.getId());
    long id = start(graph(node)).getId();
    assertThatThrownBy(() -> workflows.decide(id, true, primary.getUsername())).isInstanceOf(AccessDeniedException.class);
    jdbc.update("INSERT INTO team_members(tenant_id,team_id,user_id,team_role,enabled,created_at) VALUES(1,?,?,'MEMBER',TRUE,CURRENT_TIMESTAMP)", team.getId(), primary.getId());
    workflows.decide(id, true, primary.getUsername()); age(id, 65); workflows.reconcileProgress(id);
    assertThat(workflows.decide(id, true, lead.getUsername()).getStatus()).isEqualTo("SUCCEEDED");
    long legacy = start(Map.of("nodes", List.of(approval(1)))).getId(); age(legacy, 65); workflows.reconcileProgress(legacy);
    assertThat(active(legacy).getStatus()).isEqualTo("PENDING");
    assertThatThrownBy(() -> workflows.decide(legacy, true, lead.getUsername())).isInstanceOf(AccessDeniedException.class);
    assertThat(workflows.decide(legacy, true, primary.getUsername()).getStatus()).isEqualTo("APPROVED");
    assertThat(audits(legacy, "WORKFLOW_TASK_ESCALATED")).isZero();
  }

  private Team jdbcTeam(Team team) {
    jdbc.update("INSERT INTO teams(tenant_id,team_key,name,enabled,created_at) VALUES(1,?,?,TRUE,CURRENT_TIMESTAMP)", team.getTeamKey(), team.getName());
    team.setId(jdbc.queryForObject("SELECT id FROM teams WHERE tenant_id=1 AND team_key=?", Long.class, team.getTeamKey())); return team;
  }

  private void denied(long id) {
    assertThatThrownBy(() -> workflows.decide(id, true, lead.getUsername())).isInstanceOf(AccessDeniedException.class);
    assertThat(active(id).getApprovalsReceived()).isZero();
  }
}
