package com.gmweb.routing;

import com.gmweb.model.User;
import com.gmweb.model.Team;
import com.gmweb.repo.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.cache.PreviewCacheDependenciesChanged;
import com.gmweb.security.*;
import com.gmweb.service.AuditService;
import java.util.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DatasetAuthorization {
  private final DatasetGrantRepository grants;
  private final DatasetCatalogService catalog;
  private final RoutingContextService contexts;
  private final RoutingJson json;
  private final AuthorizationService authorization;
  private final UserRepository users;
  private final TeamRepository teams;
  private final TeamMemberRepository members;
  private final AuditService audit;
  private final ApplicationEventPublisher events;
  public DatasetAuthorization(DatasetGrantRepository grants, DatasetCatalogService catalog, RoutingContextService contexts,
      RoutingJson json, AuthorizationService authorization, UserRepository users, TeamRepository teams,
      TeamMemberRepository members, AuditService audit, ApplicationEventPublisher events) {
    this.grants = grants; this.catalog = catalog; this.contexts = contexts; this.json = json;
    this.authorization = authorization; this.users = users; this.teams = teams; this.members = members; this.audit = audit;
    this.events = events;
  }
  public void require(long datasetId, Context context) {
    requireForPlan(datasetId, context);
  }

  /** Returns the dataset and resolved scope authorized for this planning attempt. */
  public DatasetCatalogService.ScopedDataset requireForPlan(long datasetId, Context context) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    authorization.require(authentication, "query:read");
    var scoped = catalog.requireScoped(datasetId, context);
    User user = user(authentication);
    if ("ADMIN".equals(user.getRole()) && authorization.has(authentication, "config:write")) return scoped;
    List<Team> memberships = activeTeams(user);
    boolean allowed = grants.findByTenantIdAndDatasetId(TenantContext.require(), datasetId).stream()
        .filter(grant -> subjectMatches(grant.getSubjectType(), grant.getSubject(), user, memberships, scoped.dataset().getGameId()))
        .anyMatch(grant -> json.read(grant.getScopeJson(), ScopePolicy.class).matches(scoped.scope().selectors()));
    if (!allowed) throw new AccessDeniedException("当前账号没有此数据集和所选范围的读取授权");
    return scoped;
  }
  public boolean readable(long datasetId, Context context) {
    try { require(datasetId, context); return true; }
    catch (AccessDeniedException | IllegalArgumentException e) { return false; }
  }
  boolean hasConfigurationRead() {
    return authorization.has(SecurityContextHolder.getContext().getAuthentication(), "config:read");
  }

  Map<Long, List<ScopePolicy>> workspaceScopes(Long game) {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    authorization.require(authentication, "query:read");
    User user = user(authentication);
    List<Team> memberships = activeTeams(user);
    List<String> teamIds = memberships.stream().map(team -> team.getId().toString()).toList();
    Map<Long, Set<String>> candidates = new HashMap<>();
    for (var grant : grants.workspaceCandidates(TenantContext.require(), game, user.getUsername(), user.getRole(),
        teamIds.isEmpty() ? List.of("-") : teamIds)) {
      if (subjectMatches(grant.getSubjectType(), grant.getSubject(), user, memberships, grant.getGameId()))
        candidates.computeIfAbsent(grant.getGameId(), unused -> new LinkedHashSet<>()).add(grant.getScopeJson());
    }
    Map<Long, List<ScopePolicy>> scopes = new HashMap<>();
    candidates.forEach((id, policies) -> {
      List<ScopePolicy> usable = policies.stream()
          .flatMap(policy -> contexts.catalogScope(id, json.read(policy, ScopePolicy.class)).stream()).toList();
      if (!usable.isEmpty()) scopes.put(id, usable);
    });
    return scopes;
  }
  public List<GrantView> list(long datasetId) {
    catalog.require(datasetId);
    return grants.findByTenantIdAndDatasetId(TenantContext.require(), datasetId).stream().map(this::view).toList();
  }
  @Transactional public GrantView save(GrantForm form, String actor) {
    Dataset dataset = catalog.require(form.datasetId());
    catalog.lock(dataset.getId());
    contexts.validate(dataset.getGameId(), form.scope());
    if (!Set.of("USER", "ROLE", "TEAM").contains(form.subjectType())) throw new IllegalArgumentException("请选择用户、角色或团队");
    if ("USER".equals(form.subjectType()) && users.findByUsernameAndTenantId(form.subject(), TenantContext.require()).filter(User::isEnabled).isEmpty())
      throw new IllegalArgumentException("用户不存在或已停用");
    if ("ROLE".equals(form.subjectType()) && !Set.of("ADMIN", "OPERATOR", "VIEWER", "APPROVER").contains(form.subject()))
      throw new IllegalArgumentException("请选择内置角色；自定义成员可按用户或团队授权");
    if ("TEAM".equals(form.subjectType())) {
      try { teams.findByTenantIdAndId(TenantContext.require(), Long.valueOf(form.subject()))
          .filter(team -> team.isEnabled() && (team.getGameId() == null || team.getGameId() == dataset.getGameId()))
          .orElseThrow(() -> new IllegalArgumentException("团队不可用或属于其他游戏")); }
      catch (NumberFormatException e) { throw new IllegalArgumentException("请选择有效团队"); }
    }
    DatasetGrant grant = new DatasetGrant();
    grant.setTenantId(TenantContext.require()); grant.setDatasetId(form.datasetId()); grant.setSubjectType(form.subjectType());
    grant.setSubject(form.subject()); grant.setScopeJson(json.write(form.scope()));
    DatasetGrant saved = grants.save(grant);
    audit.record(actor, "DATASET_ACCESS_GRANTED", String.valueOf(dataset.getId()), "grantId=" + saved.getId() + ",subjectType=" + form.subjectType());
    events.publishEvent(new PreviewCacheDependenciesChanged(saved.getTenantId()));
    return view(saved);
  }
  @Transactional public void revoke(long id, String actor) {
    DatasetGrant grant = grants.findByTenantIdAndId(TenantContext.require(), id).orElseThrow(() -> new IllegalArgumentException("授权不存在"));
    catalog.require(grant.getDatasetId()); grants.delete(grant);
    audit.record(actor, "DATASET_ACCESS_REVOKED", String.valueOf(grant.getDatasetId()), "grantId=" + id);
    events.publishEvent(new PreviewCacheDependenciesChanged(grant.getTenantId()));
  }
  private User user(Authentication authentication) {
    return users.findByUsernameAndTenantId(authentication.getName(), TenantContext.require()).filter(User::isEnabled)
        .orElseThrow(() -> new AccessDeniedException("账号不可用"));
  }
  private List<Team> activeTeams(User user) {
    long tenant = TenantContext.require();
    return members.findByTenantIdAndUserIdAndEnabledTrue(tenant, user.getId()).stream()
        .map(member -> teams.findByTenantIdAndId(tenant, member.getTeamId()))
        .flatMap(Optional::stream).filter(Team::isEnabled).toList();
  }
  private boolean subjectMatches(String type, String subject, User user, List<Team> memberships, long game) {
    return switch (type) {
      case "USER" -> user.getUsername().equals(subject);
      case "ROLE" -> user.getRole().equals(subject);
      case "TEAM" -> memberships.stream().anyMatch(team -> team.getId().toString().equals(subject)
          && (team.getGameId() == null || team.getGameId() == game));
      default -> false;
    };
  }
  private GrantView view(DatasetGrant grant) {
    return new GrantView(grant.getId(), grant.getDatasetId(), grant.getSubjectType(), grant.getSubject(), json.read(grant.getScopeJson(), ScopePolicy.class));
  }
}
