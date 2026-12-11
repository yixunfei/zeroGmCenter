package com.gmweb.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

/**
 * H20-EXPORT-APPROVAL-HTTP-SCOPE / R1 定向组件测试（真实 H2 RBAC 行 + 手工 Authentication，
 * 不经 HTTP/登录链，自建夹具不依赖 V16/V27 种子行）。最小用例→证据：TENANT/* 正例、
 * 无 member（旧 role 回退不适用）、未映射/跨租户/删除/禁用 scope、assignment/role/permission
 * 禁用、未知 type/key、读取异常传播、既有 has/grantedPermissions 不回归。
 * 非目标：HTTP/值映射/审计/缓存（每调用即读）。
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:http-scope-d01;MODE=MySQL;DB_CLOSE_DELAY=-1",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none",
      "app.data-platform.worker.enabled=false"
    })
class ApprovalValueScopeTest {

  private static final String TARGET_PERMISSION = "export:approve";

  @Autowired AuthorizationService authorization;
  @Autowired UserRepository users;
  @Autowired TenantMemberRepository members;
  @Autowired MemberRoleAssignmentRepository assignments;
  @Autowired RoleRepository roles;
  @Autowired RolePermissionRepository rolePermissions;
  @Autowired PermissionRepository permissions;
  @Autowired ResourceScopeRepository scopes;
  @Autowired DataSource dataSource;

  private JdbcTemplate jdbc;
  private long member;
  private long role;
  private long permissionId;
  private long tenantScope;
  private long otherTenant;

  @BeforeEach
  void seed() {
    // 自建夹具：先清六表 + 全部 assignment 引用，避免污染与种子耦合
    assignments.deleteAllInBatch();
    rolePermissions.deleteAllInBatch();
    members.deleteAllInBatch();
    users.deleteAllInBatch();
    permissions.deleteAllInBatch();
    scopes.deleteAllInBatch();
    roles.deleteAllInBatch();
    jdbc = new JdbcTemplate(dataSource);
    if (otherTenant() != 1L) {
      otherTenant = otherTenant();
    }

    User actor = new User();
    actor.setUsername("scope-actor");
    actor.setPassword("test-password");
    actor.setRole("OPERATOR");
    actor.setTenantId(1L);
    actor.setEnabled(true);
    long userId = users.save(actor).getId();

    TenantMember row = new TenantMember();
    row.setTenantId(1L);
    row.setUserId(userId);
    row.setRole("OPERATOR");
    row.setEnabled(true);
    member = members.save(row).getId();

    role = role("SCOPE_APPROVER", 1L).getId();

    Permission permission = new Permission();
    permission.setPermissionKey(TARGET_PERMISSION);
    permission.setResource("export");
    permission.setAction("approve");
    permission.setEnabled(true);
    permissionId = permissions.save(permission).getId();

    RolePermission grant = new RolePermission();
    grant.setRoleId(role);
    grant.setPermissionId(permissionId);
    rolePermissions.save(grant);

    tenantScope = scope(1L, "TENANT", "*").getId();
  }

  @AfterEach
  void cleanTenantContext() {
    TenantContext.clear();
  }

  /** 第二租户需先入 tenants 表（resource_scopes 有 FK）。 */
  private long otherTenant() {
    List<Long> ids =
        jdbc.query(
            "SELECT id FROM tenants WHERE tenant_key='http-scope-t2'",
            (rs, i) -> rs.getLong(1));
    if (!ids.isEmpty()) return ids.get(0);
    jdbc.update(
        "INSERT INTO tenants (tenant_key, name) VALUES ('http-scope-t2', 'http-scope-t2')");
    return jdbc.queryForObject(
        "SELECT id FROM tenants WHERE tenant_key='http-scope-t2'", Long.class);
  }

  private Role role(String key, Long tenantId) {
    Role row = new Role();
    row.setRoleKey(key);
    row.setIdentityKey(key + "-" + (tenantId == null ? "system" : tenantId));
    row.setTenantId(tenantId);
    row.setDisplayName(key);
    row.setBuiltIn(false);
    row.setEnabled(true);
    return roles.save(row);
  }

  private ResourceScope scope(Long tenantId, String type, String key) {
    ResourceScope row = new ResourceScope();
    row.setTenantId(tenantId);
    row.setScopeType(type);
    row.setScopeKey(key);
    row.setEnabled(true);
    return scopes.save(row);
  }

  private long assign(long roleId, long scopeId) {
    return assign(roleId, scopeId, true);
  }

  private long assign(long roleId, long scopeId, boolean enabled) {
    MemberRoleAssignment row = new MemberRoleAssignment();
    row.setTenantMemberId(member);
    row.setRoleId(roleId);
    row.setScopeId(scopeId);
    row.setEnabled(enabled);
    return assignments.save(row).getId();
  }

  private UsernamePasswordAuthenticationToken authentication() {
    UsernamePasswordAuthenticationToken token =
        new UsernamePasswordAuthenticationToken("scope-actor", null, List.of());
    token.setDetails(1L);
    return token;
  }

  private boolean hasScopedPermission(String type, String key) {
    return authorization.hasScopedPermission(authentication(), TARGET_PERMISSION, type, key);
  }

  @Test
  void tenantWildcardAssignmentCovers() {
    assign(role, tenantScope);
    assertThat(hasScopedPermission("TENANT", "*")).isTrue();
    // 对照：同一身份既有资格口径 has() 按并集判权限
    assertThat(authorization.has(authentication(), TARGET_PERMISSION)).isTrue();
  }

  @Test
  void noMemberFailsClosedEvenWithLegacyRoleFallback() {
    members.deleteById(member);
    // 旧 users.role 回退对 has() 仍生效（并集语义保持）
    Role legacy = role("OPERATOR", null);
    RolePermission legacyGrant = new RolePermission();
    legacyGrant.setRoleId(legacy.getId());
    legacyGrant.setPermissionId(permissionId);
    rolePermissions.save(legacyGrant);
    assertThat(authorization.has(authentication(), TARGET_PERMISSION)).isTrue();
    // 值披露谓词无 assignment 即失败闭合，不继承旧 role 回退
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
  }

  @Test
  void disabledMemberFailsClosed() {
    TenantMember row = members.findById(member).orElseThrow();
    row.setEnabled(false);
    members.save(row);
    assign(role, tenantScope);
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
  }

  @Test
  void unmappedScopeTypeAndKeyFailClosed() {
    assign(role, scope(1L, "GAME", "game-1").getId());
    assign(role, scope(1L, "TENANT", "tenant-1").getId());
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
    // 目标 type/key 本身不构成覆盖时也失败闭合
    assertThat(hasScopedPermission("GAME", "game-1")).isFalse();
    assertThat(hasScopedPermission("ENVIRONMENT", "*")).isFalse();
  }

  @Test
  void nullOrBlankTargetTypeOrKeyFailsClosed() {
    assign(role, tenantScope);
    assertThat(hasScopedPermission(null, "*")).isFalse();
    assertThat(hasScopedPermission("TENANT", null)).isFalse();
    assertThat(hasScopedPermission(" ", "*")).isFalse();
    assertThat(hasScopedPermission("TENANT", " ")).isFalse();
  }

  @Test
  void crossTenantScopeFailsClosed() {
    assign(role, scope(otherTenant, "TENANT", "*").getId());
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
    // 对照：跨租户 scope 在既有并集口径中也不计入（两口径一致拒绝）
    assertThat(authorization.has(authentication(), TARGET_PERMISSION)).isFalse();
  }

  @Test
  void deletedScopeFailsClosedImmediately() {
    assign(role, tenantScope);
    assertThat(hasScopedPermission("TENANT", "*")).isTrue();
    // V16 外键 fk_assignment_scope ON DELETE CASCADE：删 scope 连带删 assignment 行
    scopes.deleteById(tenantScope);
    assertThat(assignments.findByTenantMemberIdAndEnabledTrue(member)).isEmpty();
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
  }

  @Test
  void disabledScopeFailsClosedAndReenabledRecovers() {
    assign(role, tenantScope);
    assertThat(hasScopedPermission("TENANT", "*")).isTrue();
    ResourceScope row = scopes.findById(tenantScope).orElseThrow();
    row.setEnabled(false);
    scopes.save(row);
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
    row.setEnabled(true);
    scopes.save(row);
    assertThat(hasScopedPermission("TENANT", "*")).isTrue();
  }

  @Test
  void disabledAssignmentFailsClosedAndReenabledRecovers() {
    long assignment = assign(role, tenantScope, false);
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
    MemberRoleAssignment row = assignments.findById(assignment).orElseThrow();
    row.setEnabled(true);
    assignments.save(row);
    assertThat(hasScopedPermission("TENANT", "*")).isTrue();
  }

  @Test
  void disabledRoleFailsClosedAndReenabledRecovers() {
    assign(role, tenantScope);
    Role row = roles.findById(role).orElseThrow();
    row.setEnabled(false);
    roles.save(row);
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
    assertThat(authorization.has(authentication(), TARGET_PERMISSION)).isFalse();
    row.setEnabled(true);
    roles.save(row);
    assertThat(hasScopedPermission("TENANT", "*")).isTrue();
  }

  @Test
  void disabledPermissionFailsClosed() {
    assign(role, tenantScope);
    Permission row = permissions.findById(permissionId).orElseThrow();
    row.setEnabled(false);
    permissions.save(row);
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
    // 既有 has() 同样失败闭合（findByPermissionKeyAndEnabledTrue）
    assertThat(authorization.has(authentication(), TARGET_PERMISSION)).isFalse();
  }

  @Test
  void unknownPermissionKeyFailsClosed() {
    assign(role, tenantScope);
    assertThat(
            authorization.hasScopedPermission(
                authentication(), "export:nonexistent", "TENANT", "*"))
        .isFalse();
  }

  @Test
  void roleWithoutTargetPermissionFailsClosed() {
    long otherRole = role("NO_EXPORT", 1L).getId();
    assign(otherRole, tenantScope);
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
    assertThat(authorization.has(authentication(), TARGET_PERMISSION)).isFalse();
  }

  @Test
  void crossTenantRoleFailsClosed() {
    long otherTenantRole = role("OTHER_TENANT_APPROVER", otherTenant).getId();
    RolePermission grant = new RolePermission();
    grant.setRoleId(otherTenantRole);
    grant.setPermissionId(permissionId);
    rolePermissions.save(grant);
    assign(otherTenantRole, tenantScope);
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
  }

  @Test
  void unauthenticatedOrMissingTenantFailsClosed() {
    assign(role, tenantScope);
    // null Authentication
    assertThat(authorization.hasScopedPermission(null, TARGET_PERMISSION, "TENANT", "*"))
        .isFalse();
    // 未认证 token（isAuthenticated=false）
    UsernamePasswordAuthenticationToken unauthenticated =
        new UsernamePasswordAuthenticationToken("scope-actor", "credentials");
    assertThat(
            authorization.hasScopedPermission(unauthenticated, TARGET_PERMISSION, "TENANT", "*"))
        .isFalse();
    // 已认证但无 details 且无 TenantContext
    UsernamePasswordAuthenticationToken noTenant =
        new UsernamePasswordAuthenticationToken("scope-actor", null, List.of());
    assertThat(authorization.hasScopedPermission(noTenant, TARGET_PERMISSION, "TENANT", "*"))
        .isFalse();
  }

  @Test
  void disabledUserFailsClosed() {
    assign(role, tenantScope);
    User row = users.findByUsernameAndTenantId("scope-actor", 1L).orElseThrow();
    row.setEnabled(false);
    users.save(row);
    assertThat(hasScopedPermission("TENANT", "*")).isFalse();
    assertThat(authorization.has(authentication(), TARGET_PERMISSION)).isFalse();
  }

  @Test
  void repositoryFailurePropagatesInsteadOfBecomingTrueOrFalse() {
    // 读取失败用 Mockito 桩（starter-test 自带）：仓储层抛 DataAccessResourceFailureException
    UserRepository failing = org.mockito.Mockito.mock(UserRepository.class);
    org.mockito.Mockito.when(failing.findByUsernameAndTenantId("scope-actor", 1L))
        .thenThrow(new DataAccessResourceFailureException("simulated repository read failure"));
    AuthorizationService failingService =
        new AuthorizationService(
            failing,
            members,
            assignments,
            roles,
            rolePermissions,
            permissions,
            scopes);
    assign(role, tenantScope);
    // 覆盖 TENANT/*：读取异常必须向上传播（未来 HTTP 映射 500），不得吞掉为 true/false
    assertThatThrownBy(
            () ->
                failingService.hasScopedPermission(
                    authentication(), TARGET_PERMISSION, "TENANT", "*"))
        .isInstanceOf(DataAccessResourceFailureException.class);
  }

  @Test
  void legacyHasAndGrantedPermissionsDoNotRegress() {
    assign(role, tenantScope);
    assertThat(authorization.has(authentication(), TARGET_PERMISSION)).isTrue();
    assertThat(authorization.grantedPermissions(authentication()))
        .contains(TARGET_PERMISSION);
    assertThat(authorization.has(authentication(), "config:read")).isFalse();
  }
}
