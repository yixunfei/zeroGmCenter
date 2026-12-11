package com.gmweb.queryexecution.approval.query;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.model.Game;
import com.gmweb.model.MemberRoleAssignment;
import com.gmweb.model.Permission;
import com.gmweb.model.ResourceScope;
import com.gmweb.model.Role;
import com.gmweb.model.RolePermission;
import com.gmweb.model.TenantMember;
import com.gmweb.model.User;
import com.gmweb.queryexecution.ExecutionContract;
import com.gmweb.queryexecution.approval.ApprovalReason;
import com.gmweb.queryexecution.approval.ApprovalSummary;
import com.gmweb.queryexecution.approval.ApprovalSummaryCodec;
import com.gmweb.queryexecution.approval.FieldExportProfile;
import com.gmweb.queryexecution.approval.ScopeCategory;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.MemberRoleAssignmentRepository;
import com.gmweb.repo.PermissionRepository;
import com.gmweb.repo.ResourceScopeRepository;
import com.gmweb.repo.RolePermissionRepository;
import com.gmweb.repo.RoleRepository;
import com.gmweb.repo.TenantMemberRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.routing.RoutingContract;
import com.gmweb.routing.RoutingJson;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 只读查询的 H2 共用夹具（H20-EXPORT-APPROVAL-HTTP-QUERY-SERVICE / R1）。
 *
 * <p>真实仓库 + 真实 {@link AuthorizationService} + 手工 Authentication，不经 HTTP 登录链；
 * 每例重建六表 RBAC 夹具并清空任务行，避免与 V16/V27 种子或其它用例耦合。任务行用 JDBC 直插，
 * 以便覆盖 NULL 事实、DB 时钟期限与损坏摘要/查询。
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:approval-query-d01;MODE=MySQL;DB_CLOSE_DELAY=-1",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none",
      "app.data-platform.worker.enabled=false"
    })
abstract class AbstractApprovalQueryH2Test {

  static final String ACTOR = "query-actor";
  static final String OWNER = "owner-a";
  static final String FINGERPRINT = "0123456789abcdef".repeat(4);
  static final String SENTINEL = "SENTINEL-7f3a9c";
  static final String RULES_VERSION = "rules-v1";

  @Autowired ExportApprovalQueryService query;
  @Autowired AuthorizationService authorization;
  @Autowired GameRepository games;
  @Autowired RoutingJson routing;
  @Autowired ObjectMapper json;
  @Autowired DataSource dataSource;
  @Autowired UserRepository users;
  @Autowired TenantMemberRepository members;
  @Autowired MemberRoleAssignmentRepository assignments;
  @Autowired RoleRepository roles;
  @Autowired RolePermissionRepository rolePermissions;
  @Autowired PermissionRepository permissions;
  @Autowired ResourceScopeRepository scopes;

  JdbcTemplate jdbc;
  long tenant = 1L;
  long otherTenant;
  long actorMember;
  long actorRole;
  long exportApprove;
  long queryRead;
  long tenantScope;

  @BeforeEach
  void resetFixture() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update("DELETE FROM dataset_execution_jobs");
    assignments.deleteAllInBatch();
    rolePermissions.deleteAllInBatch();
    members.deleteAllInBatch();
    users.deleteAllInBatch();
    permissions.deleteAllInBatch();
    scopes.deleteAllInBatch();
    roles.deleteAllInBatch();

    otherTenant = ensureTenant("approval-query-t2");

    User actor = new User();
    actor.setUsername(ACTOR);
    actor.setPassword("test-password");
    actor.setRole("OPERATOR");
    actor.setTenantId(tenant);
    actor.setEnabled(true);
    long actorUser = users.save(actor).getId();

    TenantMember member = new TenantMember();
    member.setTenantId(tenant);
    member.setUserId(actorUser);
    member.setRole("OPERATOR");
    member.setEnabled(true);
    actorMember = members.save(member).getId();

    actorRole = role("QUERY_APPROVER", tenant);
    exportApprove = permission("export:approve", "export", "approve");
    queryRead = permission("query:read", "query", "read");
    tenantScope = scope(tenant, "TENANT", "*");
  }

  @AfterEach
  void clearContexts() {
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  void signIn() {
    UsernamePasswordAuthenticationToken token =
        new UsernamePasswordAuthenticationToken(ACTOR, null, List.of());
    token.setDetails(tenant);
    SecurityContextHolder.getContext().setAuthentication(token);
    TenantContext.set(tenant);
  }

  UsernamePasswordAuthenticationToken authentication() {
    UsernamePasswordAuthenticationToken token =
        new UsernamePasswordAuthenticationToken(ACTOR, null, List.of());
    token.setDetails(tenant);
    return token;
  }

  void grant(long permissionId) {
    RolePermission grant = new RolePermission();
    grant.setRoleId(actorRole);
    grant.setPermissionId(permissionId);
    rolePermissions.save(grant);
  }

  long assign(long scopeId) {
    return assign(actorRole, scopeId, true);
  }

  long assign(long roleId, long scopeId, boolean enabled) {
    MemberRoleAssignment row = new MemberRoleAssignment();
    row.setTenantMemberId(actorMember);
    row.setRoleId(roleId);
    row.setScopeId(scopeId);
    row.setEnabled(enabled);
    return assignments.save(row).getId();
  }

  long activeGame(long tenantId) {
    return game(tenantId, true);
  }

  long disabledGame(long tenantId) {
    return game(tenantId, false);
  }

  long scope(long tenantId, String type, String key) {
    ResourceScope row = new ResourceScope();
    row.setTenantId(tenantId);
    row.setScopeType(type);
    row.setScopeKey(key);
    row.setEnabled(true);
    return scopes.save(row).getId();
  }

  String validSummary() {
    return ApprovalSummaryCodec.encode(
        new ApprovalSummary(
            new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, 5000),
            new ApprovalSummary.EstimateSize(ApprovalSummary.Kind.UNKNOWN, null, 4_000_000),
            List.of(ApprovalReason.SENSITIVE_FIELDS, ApprovalReason.SIZE_UNKNOWN),
            FieldExportProfile.SENSITIVE_OR_MASKED,
            ScopeCategory.SELF_SINGLE_GAME,
            true));
  }

  String specJson() {
    RoutingContract.PreviewRequest definition =
        new RoutingContract.PreviewRequest(
            new RoutingContract.Context(1L, null, null, 3L),
            List.of("player_id", "status"),
            List.of(
                new Filter("status", Operator.EQ, SENTINEL),
                new Filter("player_id", Operator.IN, List.of(101, 202, 303))),
            List.of(new Sort("player_id", false)),
            100);
    return routing.write(
        new ExecutionContract.Spec(
            9L,
            definition,
            new RoutingContract.ExecutionStamp(9L, 11L, 13L, 17L, Map.of("dataset", 2L))));
  }

  long insertJob(
      long tenantId,
      long gameId,
      String owner,
      String status,
      String approvalState,
      Instant pendingExpiresAt,
      String fingerprint,
      String rulesVersion,
      Long maxRows,
      Long maxBytes,
      String format,
      String summaryJson,
      String specJson) {
    String requestKey = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO dataset_execution_jobs (tenant_id, game_id, owner, question_id,"
            + " question_version, name, request_key, spec_json, policy_stamp, status,"
            + " approval_state, approval_fingerprint, approval_rules_version, allowed_max_rows,"
            + " allowed_max_bytes, format, pending_expires_at, approval_summary_json, created_at)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, CURRENT_TIMESTAMP)",
        tenantId,
        gameId,
        owner,
        7L,
        3L,
        "每日留存导出",
        requestKey,
        specJson,
        "policy-stamp",
        status,
        approvalState,
        fingerprint,
        rulesVersion,
        maxRows,
        maxBytes,
        format,
        pendingExpiresAt == null ? null : Timestamp.from(pendingExpiresAt),
        summaryJson);
    return jdbc.queryForObject(
        "SELECT id FROM dataset_execution_jobs WHERE request_key=?", Long.class, requestKey);
  }

  long pendingJob(String owner, long gameId) {
    return insertJob(
        tenant,
        gameId,
        owner,
        "QUEUED",
        "PENDING",
        Instant.now().plusSeconds(3600),
        FINGERPRINT,
        RULES_VERSION,
        5000L,
        4_000_000L,
        "CSV",
        validSummary(),
        specJson());
  }

  private long game(long tenantId, boolean enabled) {
    Game row = new Game();
    row.setTenantId(tenantId);
    row.setGameKey(UUID.randomUUID().toString());
    row.setName("approval-query-game");
    row.setEnabled(enabled);
    return games.save(row).getId();
  }

  private long role(String key, Long tenantId) {
    Role row = new Role();
    row.setRoleKey(key);
    row.setIdentityKey(key + "-" + (tenantId == null ? "system" : tenantId));
    row.setTenantId(tenantId);
    row.setDisplayName(key);
    row.setBuiltIn(false);
    row.setEnabled(true);
    return roles.save(row).getId();
  }

  private long permission(String key, String resource, String action) {
    Permission row = new Permission();
    row.setPermissionKey(key);
    row.setResource(resource);
    row.setAction(action);
    row.setEnabled(true);
    return permissions.save(row).getId();
  }

  private long ensureTenant(String key) {
    List<Long> ids =
        jdbc.query("SELECT id FROM tenants WHERE tenant_key=?", (rs, index) -> rs.getLong(1), key);
    if (!ids.isEmpty()) return ids.get(0);
    jdbc.update("INSERT INTO tenants (tenant_key, name) VALUES (?,?)", key, key);
    return jdbc.queryForObject("SELECT id FROM tenants WHERE tenant_key=?", Long.class, key);
  }
}
