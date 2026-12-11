package com.gmweb.security;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.service.LegacyExportArtifactFacts.ArtifactScope;
import java.time.Instant;
import java.util.*;
import java.util.function.BiPredicate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

@Service("authorizationService")
public class AuthorizationService {
  private final UserRepository users;
  private final TenantMemberRepository members;
  private final MemberRoleAssignmentRepository assignments;
  private final RoleRepository roles;
  private final RolePermissionRepository rolePermissions;
  private final PermissionRepository permissions;
  private final ResourceScopeRepository scopes;

  public AuthorizationService(
      UserRepository users,
      TenantMemberRepository members,
      MemberRoleAssignmentRepository assignments,
      RoleRepository roles,
      RolePermissionRepository rolePermissions,
      PermissionRepository permissions,
      ResourceScopeRepository scopes) {
    this.users = users;
    this.members = members;
    this.assignments = assignments;
    this.roles = roles;
    this.rolePermissions = rolePermissions;
    this.permissions = permissions;
    this.scopes = scopes;
  }

  public boolean has(Authentication authentication, String permission) {
    return hasPermission(permissionIds(authentication), permission);
  }

  public boolean hasTenantPermission(Authentication authentication, String permission) {
    return hasPermission(permissionIds(authentication, null, null, ApprovalValueScope::tenantWildcard), permission);
  }

  public boolean hasResourcePermission(Authentication authentication, String permission, Long gameId,
      Long environmentId, Long zoneId) {
    var target = new ApprovalValueScope.Target(gameId, environmentId, zoneId);
    return hasPermission(permissionIds(authentication, null, null, target::covers), permission);
  }

  /** A current role and permission must come from the same assignment covering this resource. */
  public boolean hasResourceRolePermission(Authentication authentication, String roleKey, String permission,
      Long gameId, Long environmentId, Long zoneId) {
    if (authentication == null || !authentication.isAuthenticated() || authentication instanceof AnonymousAuthenticationToken
        || roleKey == null || roleKey.isBlank()) return false;
    Long tenant = tenant(authentication);
    if (tenant == null) return false;
    User user = users.findByUsernameAndTenantId(authentication.getName(), tenant).filter(User::isEnabled).orElse(null);
    if (user == null) return false;
    TenantMember member = members.findByTenantIdAndUserId(tenant, user.getId())
        .filter(value -> value.isActiveAt(Instant.now())).orElse(null);
    Long permissionId = permissions.findByPermissionKeyAndEnabledTrue(permission).map(Permission::getId).orElse(null);
    if (member == null || permissionId == null) return false;
    var target = new ApprovalValueScope.Target(gameId, environmentId, zoneId);
    for (var assignment : assignments.findByTenantMemberIdAndEnabledTrue(member.getId())) {
      Role role = roles.findById(assignment.getRoleId()).orElse(null);
      ResourceScope scope = scopes.findById(assignment.getScopeId()).orElse(null);
      if (isGrantingRole(role, tenant) && roleKey.equals(role.getRoleKey()) && roleHasPermission(role.getId(), permissionId)
          && isScopeInTenant(scope, tenant) && target.covers(scope.getScopeType(), scope.getScopeKey())) return true;
    }
    return false;
  }

  private boolean hasPermission(Set<Long> ids, String permission) {
    return !ids.isEmpty()
        && permissions
            .findByPermissionKeyAndEnabledTrue(permission)
            .map(value -> ids.contains(value.getId()))
            .orElse(false);
  }

  /** Recipient preparation must bind the username lookup to the row already read in its transaction. */
  public boolean hasForRecipient(Authentication authentication, String permission, long tenantId, long userId) {
    if (tenantId <= 0 || userId <= 0 || !Objects.equals(tenantId, tenant(authentication)))
      throw new IllegalStateException("Recipient authorization failed");
    Set<Long> ids = permissionIds(authentication, tenantId, userId);
    return !ids.isEmpty()
        && permissions.findByPermissionKeyAndEnabledTrue(permission)
            .map(value -> ids.contains(value.getId())).orElse(false);
  }

  public List<String> grantedPermissions(Authentication authentication) {
    return permissions.findAllById(permissionIds(authentication)).stream()
        .filter(Permission::isEnabled)
        .map(Permission::getPermissionKey)
        .sorted()
        .toList();
  }

  private Set<Long> permissionIds(Authentication authentication) {
    return permissionIds(authentication, null, null);
  }

  private Set<Long> permissionIds(Authentication authentication, Long expectedTenant, Long expectedUser) {
    return permissionIds(authentication, expectedTenant, expectedUser, null);
  }

  private Set<Long> permissionIds(Authentication authentication, Long expectedTenant, Long expectedUser,
      BiPredicate<String, String> coverage) {
    if (authentication == null || !authentication.isAuthenticated()) return Set.of();
    Long tenant = tenant(authentication);
    if (tenant == null) return Set.of();
    User user = users.findByUsernameAndTenantId(authentication.getName(), tenant).orElse(null);
    if (expectedUser != null && (user == null || !Objects.equals(expectedTenant, tenant)
        || !Objects.equals(expectedTenant, user.getTenantId()) || !Objects.equals(expectedUser, user.getId())))
      throw new IllegalStateException("Recipient authorization failed");
    if (user == null || !user.isEnabled()) return Set.of();
    TenantMember member = (coverage != null ? members.findByTenantIdAndUserId(tenant, user.getId())
        : members.findByTenantIdAndUserIdAndEnabledTrue(tenant, user.getId())).orElse(null);
    Set<Long> roleIds = new HashSet<>();
    if (member == null) {
      roles
          .findByRoleKeyAndTenantIdIsNull(user.getRole())
          .filter(Role::isEnabled)
          .ifPresent(role -> roleIds.add(role.getId()));
    } else if (coverage == null || member.isActiveAt(Instant.now())) {
      for (MemberRoleAssignment assignment :
          assignments.findByTenantMemberIdAndEnabledTrue(member.getId())) {
        Role role = roles.findById(assignment.getRoleId()).orElse(null);
        ResourceScope scope = scopes.findById(assignment.getScopeId()).orElse(null);
        // 与 hasScopedPermission 共享同一 role/scope 有效性解释，避免两套 RBAC 漂移
        if (isGrantingRole(role, tenant) && isScopeInTenant(scope, tenant)
            && (coverage == null || coverage.test(scope.getScopeType(), scope.getScopeKey())))
          roleIds.add(role.getId());
      }
    }
    Set<Long> ids = new HashSet<>();
    for (Long role : roleIds)
      rolePermissions.findByRoleId(role).forEach(value -> ids.add(value.getPermissionId()));
    return ids;
  }

  public void require(Authentication authentication, String permission) {
    if (!has(authentication, permission))
      throw new AccessDeniedException("Missing permission: " + permission);
  }

  public boolean hasScope(Authentication authentication, String type, String key) {
    Long tenant = tenant(authentication);
    return tenant != null
        && scopes.findByTenantIdAndScopeTypeAndScopeKeyAndEnabledTrue(tenant, type, key).isPresent()
        && has(authentication, "config:read");
  }

  /**
   * 审批值披露范围谓词（H20-EXPORT-APPROVAL-HTTP-SCOPE / R1，R3 设计 §4.2）。
   *
   * <p>失败闭合：缺身份/租户/启用 member、无 assignment（含旧 users.role 回退）、
   * assignment/role/scope 禁用或删除、scope 跨租户、目标 permission 不存在或未授予、
   * scopeType/scopeKey 不构成 {@link ApprovalValueScope#tenantWildcard} 覆盖——一律 false。
   * Repository 读取异常原样向上传播（未来 HTTP 映射 500），不改写为 true/false。
   * 每次调用重新读取启用关系，不缓存；scope 删除/禁用立即失效。
   *
   * <p>与 {@link #has(Authentication, String)} 的区别：has 只验证权限并集（裁决资格，
   * G-1 tenant-level）；本方法额外要求权限来自某个绑定启用 ResourceScope 的启用
   * assignment，且该 scope 构成 TENANT/* 覆盖。不改变 has/require/grantedPermissions
   * 与 permissionIds 的旧 role 回退/并集语义。
   */
  public boolean hasScopedPermission(
      Authentication authentication, String permission, String scopeType, String scopeKey) {
    return resolveScopedPermission(authentication, permission, scopeType, scopeKey).covering();
  }

  /**
   * 同一谓词的结果化只读 API（H20-EXPORT-APPROVAL-HTTP-QUERY-SERVICE / R1）：覆盖成立或给出
   * 受控原因 {@link ApprovalValueScopeReason}。解析纪律、失败闭合与读取异常传播与
   * {@link #hasScopedPermission} 完全一致——本方法是唯一实现，boolean 版本只是它的投影，
   * 因此不存在第二套 RBAC 解释。
   */
  public ScopedPermissionOutcome resolveScopedPermission(
      Authentication authentication, String permission, String scopeType, String scopeKey) {
    if (authentication == null || !authentication.isAuthenticated())
      return ScopedPermissionOutcome.denied(ApprovalValueScopeReason.NO_ASSIGNMENT);
    if (!ApprovalValueScope.tenantWildcard(scopeType, scopeKey))
      return ScopedPermissionOutcome.denied(ApprovalValueScopeReason.NO_COVERING_SCOPE);
    Long tenant = tenant(authentication);
    if (tenant == null) return ScopedPermissionOutcome.denied(ApprovalValueScopeReason.NO_ASSIGNMENT);
    return resolveAssignmentPermission(tenant, authentication, permission, ApprovalValueScope::tenantWildcard, false);
  }

  /** Scope matching for export approval details. Decision eligibility still uses the permission union. */
  public ScopedPermissionOutcome resolveApprovalValuePermission(
      long tenantId, Authentication authentication, ApprovalValueScope.Target target) {
    if (tenantId <= 0 || target == null || authentication == null || !authentication.isAuthenticated()
        || authentication instanceof AnonymousAuthenticationToken || authentication.getName() == null
        || authentication.getName().isBlank() || !Objects.equals(tenantId, tenant(authentication))) {
      return ScopedPermissionOutcome.denied(ApprovalValueScopeReason.NO_ASSIGNMENT);
    }
    return resolveAssignmentPermission(tenantId, authentication, "export:approve", target::covers, true);
  }

  /**
   * Current caller's legacy download coverage only, never a complete download authorization.
   * Uses the same assignment traversal and validity predicates as approval disclosure, with
   * a separate captured-scope policy. No legacy users.role fallback, cache or exception conversion.
   */
  public DownloadSubjectOutcome resolveLegacyDownloadPermission(
      long tenantId, Authentication authentication, ArtifactScope artifactScope) {
    if (tenantId <= 0 || artifactScope == null || authentication == null
        || !authentication.isAuthenticated() || authentication instanceof AnonymousAuthenticationToken
        || authentication.getName() == null || authentication.getName().isBlank()
        || !Objects.equals(tenantId, tenant(authentication))) return DownloadSubjectOutcome.DENIED;
    ScopedPermissionOutcome outcome = resolveAssignmentPermission(
        tenantId, authentication, "export:download",
        (type, key) -> LegacyArtifactScopeCoverage.covers(type, key, artifactScope), false);
    return outcome.covering() ? DownloadSubjectOutcome.COVERED : DownloadSubjectOutcome.DENIED;
  }

  /** Controlled result; no identity, scope key, JPA entity or permission list escapes. */
  public enum DownloadSubjectOutcome { COVERED, DENIED }

  private ScopedPermissionOutcome resolveAssignmentPermission(
      Long tenant, Authentication authentication, String permission,
      BiPredicate<String, String> covers, boolean preferWidest) {
    User user = users.findByUsernameAndTenantId(authentication.getName(), tenant).orElse(null);
    if (user == null || !user.isEnabled())
      return ScopedPermissionOutcome.denied(ApprovalValueScopeReason.NO_ASSIGNMENT);
    TenantMember member =
        members.findByTenantIdAndUserIdAndEnabledTrue(tenant, user.getId()).orElse(null);
    if (member == null) // 无 member（旧 role 回退）无 assignment，失败闭合
      return ScopedPermissionOutcome.denied(ApprovalValueScopeReason.NO_ASSIGNMENT);
    Long permissionId =
        permissions
            .findByPermissionKeyAndEnabledTrue(permission)
            .map(Permission::getId)
            .orElse(null);
    if (permissionId == null) // 未知/禁用 permission
      return ScopedPermissionOutcome.denied(ApprovalValueScopeReason.NO_COVERING_SCOPE);
    List<MemberRoleAssignment> candidates =
        assignments.findByTenantMemberIdAndEnabledTrue(member.getId());
    if (candidates.isEmpty())
      return ScopedPermissionOutcome.denied(ApprovalValueScopeReason.NO_ASSIGNMENT);
    boolean unmapped = false;
    ApprovalValueScope best = null;
    for (MemberRoleAssignment assignment : candidates) {
      Role role = roles.findById(assignment.getRoleId()).orElse(null);
      ResourceScope scope = scopes.findById(assignment.getScopeId()).orElse(null);
      if (!isGrantingRole(role, tenant) || !roleHasPermission(role.getId(), permissionId)) continue;
      if (!isScopeInTenant(scope, tenant)) continue;
      if (covers.test(scope.getScopeType(), scope.getScopeKey())) {
        ApprovalValueScope match = ApprovalValueScope.valueOf(scope.getScopeType());
        if (!preferWidest || match == ApprovalValueScope.TENANT) return ScopedPermissionOutcome.granted(match);
        if (best == null || match.compareTo(best) < 0) best = match;
      } else {
        unmapped = true;
      }
    }
    if (best != null) return ScopedPermissionOutcome.granted(best);
    return ScopedPermissionOutcome.denied(
        unmapped
            ? ApprovalValueScopeReason.UNMAPPED_SCOPE
            : ApprovalValueScopeReason.NO_COVERING_SCOPE);
  }

  private boolean isGrantingRole(Role role, Long tenant) {
    return role != null
        && role.isEnabled()
        && (role.getTenantId() == null || tenant.equals(role.getTenantId()));
  }

  /** 既有并集口径：启用 role + 启用且同租户 scope 即计入（不要求 TENANT/* 覆盖）。 */
  private boolean isScopeInTenant(ResourceScope scope, Long tenant) {
    return scope != null && scope.isEnabled() && tenant.equals(scope.getTenantId());
  }

  private boolean roleHasPermission(Long roleId, Long permissionId) {
    return rolePermissions.findByRoleId(roleId).stream()
        .anyMatch(value -> value.getPermissionId().equals(permissionId));
  }

  private Long tenant(Authentication authentication) {
    if (authentication == null) return null;
    Object details = authentication.getDetails();
    return details instanceof Number number ? number.longValue() : TenantContext.get();
  }
}
