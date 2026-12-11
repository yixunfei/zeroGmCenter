package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationExceptionHandler;
import com.gmweb.web.WorkflowController;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** Real database authorization and transaction fixtures shared by H2 and isolated MySQL. */
abstract class WorkflowEscalationFixture {
  @Autowired WorkflowService workflows;
  @Autowired WorkflowDefinitionService definitions;
  @Autowired WorkflowApprovalEscalation escalation;
  @Autowired WorkflowProgressWorker worker;
  @Autowired WorkflowInstanceRepository instances;
  @Autowired WorkflowTaskRepository tasks;
  @Autowired WorkflowDefinitionRepository definitionRows;
  @Autowired UserRepository users;
  @Autowired RoleRepository roles;
  @Autowired TenantMemberRepository members;
  @Autowired MemberRoleAssignmentRepository assignments;
  @Autowired ResourceScopeRepository scopes;
  @Autowired RolePermissionRepository grants;
  @Autowired PermissionRepository permissions;
  @Autowired GameRepository games;
  @Autowired TenantRepository tenants;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @Autowired WorkflowController controller;
  @Autowired PlatformTransactionManager transactionManager;
  MockMvc mvc;
  String prefix;
  User owner, primary, peer, lead, viewer;
  Role leadRole;
  TenantMember leadMember;
  MemberRoleAssignment leadAssignment;
  ResourceScope scope, otherScope;
  Game game;

  @BeforeEach void fixture() {
    TenantContext.set(1L);
    prefix = "wf-" + UUID.randomUUID().toString().substring(0, 8);
    game = game("one");
    scope = scope(game.getId());
    otherScope = scope(game("two").getId());
    leadRole = role("lead", true);
    owner = user("owner", leadRole); primary = user("first", leadRole);
    peer = user("peer", leadRole); lead = user("lead", leadRole);
    viewer = user("viewer", role("reader", false));
    leadMember = members.findByTenantIdAndUserId(1L, lead.getId()).orElseThrow();
    leadAssignment = assignments.findByTenantMemberIdAndEnabledTrue(leadMember.getId()).get(0);
    TenantContext.setGame(game.getId());
    mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new OperationExceptionHandler()).build();
  }

  @AfterEach void clear() { TenantContext.clear(); SecurityContextHolder.clearContext(); }

  Map<String, Object> approval(int required) {
    var result = new LinkedHashMap<String, Object>();
    result.put("key", "review"); result.put("type", "APPROVAL"); result.put("next", "end");
    result.put("approvalsRequired", required);
    result.put("approvers", List.of(primary.getUsername(), peer.getUsername()));
    result.put("escalateAfterSeconds", 60); result.put("escalateToRole", leadRole.getRoleKey());
    return result;
  }

  Map<String, Object> graph(Map<String, Object> approval) {
    return Map.of("runtime", "GRAPH", "nodes", List.of(Map.of("key", "start", "type", "START", "next", "review"),
        approval, Map.of("key", "end", "type", "END")));
  }

  WorkflowInstance start(Map<String, Object> definition) {
    String key = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    workflows.define(key, 1, definition, owner.getUsername());
    return workflows.start(key, 1, "support-review", prefix, key, owner.getUsername(), null);
  }

  WorkflowTask active(long id) {
    String node = workflows.get(id).getCurrentNode();
    return workflows.taskList(id).stream().filter(t -> t.getNodeKey().equals(node)).findFirst().orElseThrow();
  }

  void age(long id, int seconds) {
    var task = active(id); task.setStartedAt(Instant.now().minusSeconds(seconds)); tasks.saveAndFlush(task);
  }

  void applyAt(long id, String node, Instant now) {
    new TransactionTemplate(transactionManager).executeWithoutResult(ignored -> {
      var instance = instances.lockInstance(1L, id).orElseThrow();
      var task = tasks.findByTenantIdAndInstanceIdOrderByIdAsc(1L, id).stream()
          .filter(t -> t.getNodeKey().equals(node)).findFirst().orElseThrow();
      escalation.apply(instance, task, now);
    });
  }

  long audits(long id, String action) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE tenant_id=1 AND target=? AND action=?",
        Long.class, Long.toString(id), action);
  }

  UsernamePasswordAuthenticationToken authenticate(User user) {
    var token = new UsernamePasswordAuthenticationToken(user.getUsername(), null, List.of());
    token.setDetails(1L); SecurityContextHolder.getContext().setAuthentication(token); return token;
  }

  void race(Runnable... actions) throws Exception {
    var pool = Executors.newFixedThreadPool(actions.length);
    var barrier = new CyclicBarrier(actions.length);
    try {
      var futures = new ArrayList<Future<?>>();
      for (var action : actions) futures.add(pool.submit(() -> {
        TenantContext.set(1L);
        try { barrier.await(10, TimeUnit.SECONDS); action.run(); return null; }
        finally { TenantContext.clear(); SecurityContextHolder.clearContext(); }
      }));
      for (var future : futures) future.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
      if (!pool.awaitTermination(10, TimeUnit.SECONDS)) throw new IllegalStateException("Workflow race threads remain active");
    }
  }

  Role role(String suffix, boolean approve) {
    var role = new Role(); role.setRoleKey(prefix + "-" + suffix); role.setTenantId(1L);
    role.setIdentityKey("tenant:1:" + role.getRoleKey()); role.setDisplayName(role.getRoleKey());
    role = roles.saveAndFlush(role);
    grant(role, "workflow:read"); if (approve) grant(role, "workflow:approve"); return role;
  }

  void grant(Role role, String key) {
    var row = new RolePermission(); row.setRoleId(role.getId());
    row.setPermissionId(permissions.findByPermissionKeyAndEnabledTrue(key).orElseThrow().getId()); grants.saveAndFlush(row);
  }

  User user(String suffix, Role role) {
    var user = new User(); user.setTenantId(1L); user.setUsername(prefix + "-" + suffix);
    user.setRole("VIEWER"); user.setPassword("unused"); user = users.saveAndFlush(user);
    var member = new TenantMember(); member.setTenantId(1L); member.setUserId(user.getId()); member = members.saveAndFlush(member);
    var assignment = new MemberRoleAssignment(); assignment.setTenantMemberId(member.getId());
    assignment.setRoleId(role.getId()); assignment.setScopeId(scope.getId()); assignments.saveAndFlush(assignment); return user;
  }

  private Game game(String suffix) {
    var game = new Game(); game.setTenantId(1L); game.setGameKey(prefix + "-" + suffix); game.setName(prefix + " " + suffix);
    return games.saveAndFlush(game);
  }

  private ResourceScope scope(long game) {
    var scope = new ResourceScope(); scope.setTenantId(1L); scope.setScopeType("GAME"); scope.setScopeKey(Long.toString(game));
    return scopes.saveAndFlush(scope);
  }
}
